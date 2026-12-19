"""Arrow Flight SQL integration tests, run against a live OpenCanard server by run.sh.

Covers the standard ADBC Flight SQL driver (statements, updates, prepared statements with parameters, catalog
metadata, user to database routing, errors) and checks that OpenCanard's own protocol (raw SQL in the Flight
descriptor, used by the bundled JDBC driver and DBeaver plugin) still works next to it.
"""
import base64
import os

import adbc_driver_flightsql.dbapi as flight_sql
import adbc_driver_manager
import pyarrow.flight as flight
import pytest

URI = os.environ.get("OC_FLIGHT_URI", "grpc://localhost:8815")
ADMIN = (os.environ.get("OC_ADMIN_USER", "admin"), os.environ.get("OC_ADMIN_PASSWORD", "admin-pw"))
ALICE = ("alice", "alice-pw")
BOB = ("bob", "bob-pw")


def connect(user):
    return flight_sql.connect(URI, db_kwargs={"username": user[0], "password": user[1]}, autocommit=True)


def query(conn, sql, params=None):
    with conn.cursor() as cur:
        cur.execute(sql, params)
        return cur.fetch_arrow_table()


@pytest.fixture(scope="module")
def alice():
    conn = connect(ALICE)
    with conn.cursor() as cur:
        cur.execute("DROP TABLE IF EXISTS fruit")
        cur.execute("CREATE TABLE fruit(id INTEGER PRIMARY KEY, name VARCHAR NOT NULL, price DECIMAL(6,2))")
    yield conn
    conn.close()


# ---------- statements ----------

def test_select_returns_arrow_types(alice):
    table = query(alice, "SELECT 42 AS answer, 'duck' AS word, 1.5::DOUBLE AS d, DATE '2026-11-07' AS day")
    assert table.num_rows == 1
    assert table.column("answer").to_pylist() == [42]
    assert table.column("word").to_pylist() == ["duck"]
    assert str(table.schema.field("day").type).startswith("date32")


def test_large_result_streams_in_batches(alice):
    table = query(alice, "SELECT range AS n FROM range(100000)")
    assert table.num_rows == 100000
    assert table.column("n").to_pylist()[-1] == 99999


def test_nested_types(alice):
    table = query(alice, "SELECT [1, 2, 3] AS l, {'a': 1, 'b': 'x'} AS s")
    assert table.column("l").to_pylist() == [[1, 2, 3]]
    assert table.column("s").to_pylist() == [{"a": 1, "b": "x"}]


def test_ddl_through_query_path(alice):
    with alice.cursor() as cur:
        cur.execute("CREATE OR REPLACE TABLE scratch AS SELECT 1 AS x")
        cur.fetch_arrow_table()  # no rows, but must not fail
    assert query(alice, "SELECT x FROM scratch").column("x").to_pylist() == [1]


def test_execute_update_counts_rows(alice):
    stmt = adbc_driver_manager.AdbcStatement(alice.adbc_connection)
    try:
        stmt.set_sql_query("INSERT INTO fruit VALUES (100, 'temp', 1.00), (101, 'temp', 2.00)")
        assert stmt.execute_update() == 2
        stmt.set_sql_query("DELETE FROM fruit WHERE name = 'temp'")
        assert stmt.execute_update() == 2
    finally:
        stmt.close()


# ---------- prepared statements ----------

def test_prepared_insert_and_select(alice):
    with alice.cursor() as cur:
        cur.execute("INSERT INTO fruit VALUES (?, ?, ?)", (1, "apple", 1.25))
        cur.executemany("INSERT INTO fruit VALUES (?, ?, ?)", [(2, "banana", 0.5), (3, "cherry", 4.0)])
    table = query(alice, "SELECT name FROM fruit WHERE id = ?", (2,))
    assert table.column("name").to_pylist() == ["banana"]
    table = query(alice, "SELECT count(*) AS c FROM fruit WHERE id <= ?", (3,))
    assert table.column("c").to_pylist() == [3]


def test_prepared_statement_runs_again_with_new_parameters(alice):
    with alice.cursor() as cur:
        names = []
        for i in (1, 3):
            cur.execute("SELECT name FROM fruit WHERE id = ?", (i,))
            names.append(cur.fetchone()[0])
    assert names == ["apple", "cherry"]


# ---------- catalog metadata ----------

def test_get_info_names_the_server(alice):
    info = alice.adbc_get_info()
    assert info.get("vendor_name") == "OpenCanard"


def test_get_objects_lists_the_users_own_table(alice):
    objects = alice.adbc_get_objects(depth="all").read_all().to_pylist()
    tables = {
        (catalog["catalog_name"], schema["db_schema_name"], table["table_name"]): table
        for catalog in objects
        for schema in catalog["catalog_db_schemas"] or []
        for table in schema["db_schema_tables"] or []
    }
    key = next(k for k in tables if k[2] == "fruit")
    columns = [c["column_name"] for c in tables[key]["table_columns"]]
    assert columns == ["id", "name", "price"]


def test_get_table_schema(alice):
    schema = alice.adbc_get_table_schema("fruit", db_schema_filter="main")
    assert schema.names == ["id", "name", "price"]
    assert str(schema.field("id").type) == "int32"


def test_get_table_types(alice):
    assert len(alice.adbc_get_table_types()) > 0


# ---------- routing and security ----------

def test_users_only_see_their_own_database(alice):
    with connect(BOB) as bob:
        with pytest.raises(adbc_driver_manager.Error):
            query(bob, "SELECT * FROM fruit")
    with connect(ADMIN) as admin:
        users = query(admin, "SELECT username FROM opencanard_users ORDER BY 1").column("username").to_pylist()
        assert "alice" in users and "bob" in users
    with pytest.raises(adbc_driver_manager.Error):
        query(alice, "SELECT * FROM opencanard_users")


def test_wrong_password_is_refused():
    with pytest.raises(adbc_driver_manager.Error):
        with connect(("alice", "wrong")) as conn:
            query(conn, "SELECT 1")


def test_sql_errors_are_reported(alice):
    with pytest.raises(adbc_driver_manager.ProgrammingError) as error:
        query(alice, "SELECT * FROM no_such_table")
    assert "no_such_table" in str(error.value)


# ---------- OpenCanard's own protocol still works ----------

def basic(user):
    token = base64.b64encode(f"{user[0]}:{user[1]}".encode()).decode()
    return flight.FlightCallOptions(headers=[(b"authorization", f"Basic {token}".encode())])


def test_raw_sql_descriptor_still_works():
    client = flight.FlightClient(URI)
    options = basic(ALICE)
    info = client.get_flight_info(flight.FlightDescriptor.for_command(b"SELECT 7 AS seven"), options)
    table = client.do_get(info.endpoints[0].ticket, options).read_all()
    assert table.column("seven").to_pylist() == [7]


def test_basic_login_issues_a_bearer_token_that_works():
    client = flight.FlightClient(URI)
    header = client.authenticate_basic_token(*ALICE)
    assert header[1].startswith(b"Bearer ")
    options = flight.FlightCallOptions(headers=[header])
    info = client.get_flight_info(flight.FlightDescriptor.for_command(b"SELECT 8 AS eight"), options)
    assert client.do_get(info.endpoints[0].ticket, options).read_all().column("eight").to_pylist() == [8]


def test_made_up_bearer_token_is_refused():
    client = flight.FlightClient(URI)
    options = flight.FlightCallOptions(headers=[(b"authorization", b"Bearer not-a-real-token")])
    with pytest.raises(flight.FlightUnauthenticatedError):
        client.get_flight_info(flight.FlightDescriptor.for_command(b"SELECT 1"), options)


# ---------- authentication on the Flight port (issue #11) ----------

import hashlib
import hmac
import json
import time
import urllib.request
import urllib.error

REST = os.environ.get("OC_REST_URI", "http://localhost:8084")
# The tests sign their own tokens with the server's key: run.sh passes the content of metadata/jwt.key
JWT_SECRET = os.environ["OC_JWT_SECRET"]


def b64url(data):
    if isinstance(data, (dict, list)):
        data = json.dumps(data, separators=(",", ":")).encode()
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def make_jwt(claims, secret=JWT_SECRET, alg="HS256"):
    head = b64url({"alg": alg, "typ": "JWT"}) + "." + b64url(claims)
    if alg == "none":
        return head + "."
    signature = hmac.new(secret.encode(), head.encode(), hashlib.sha256).digest()
    return head + "." + b64url(signature)


def claims(sub, **extra):
    now = int(time.time())
    base = {"iss": "opencanard", "sub": sub, "iat": now, "exp": now + 600}
    base.update(extra)
    return {k: v for k, v in base.items() if v is not None}


def rest(method, path, body=None, auth=None, token=None):
    request = urllib.request.Request(REST + path, method=method,
                                     data=json.dumps(body).encode() if body is not None else None)
    request.add_header("Content-Type", "application/json")
    if auth:
        request.add_header("Authorization", "Basic " + base64.b64encode(f"{auth[0]}:{auth[1]}".encode()).decode())
    if token:
        request.add_header("Authorization", "Bearer " + token)
    with urllib.request.urlopen(request) as response:
        text = response.read()
        return json.loads(text) if text else None


def rest_login(user):
    return rest("POST", "/api/login", {"username": user[0], "password": user[1]})["token"]


def with_header(value):
    return flight.FlightCallOptions(headers=[(b"authorization", value.encode())]) if value is not None else None


def run(options, sql=b"SELECT 1 AS one"):
    client = flight.FlightClient(URI)
    info = client.get_flight_info(flight.FlightDescriptor.for_command(sql), options)
    return client.do_get(info.endpoints[0].ticket, options).read_all()


def refused(options):
    with pytest.raises(flight.FlightUnauthenticatedError):
        run(options)


def test_no_authorization_header_is_refused():
    refused(None)


def test_unsupported_scheme_is_refused():
    refused(with_header("Digest username=alice"))


@pytest.mark.parametrize("value", ["Basic !!!not-base64!!!", "Basic " + base64.b64encode(b"no-colon").decode(), "Basic "])
def test_malformed_basic_is_refused_not_an_internal_error(value):
    refused(with_header(value))


def test_wrong_password_and_unknown_user_are_refused_on_the_raw_port():
    refused(basic(("alice", "wrong")))
    refused(basic(("nobody", "whatever")))


def test_jwt_from_the_rest_login_works_on_the_flight_port(alice):
    token = rest_login(ALICE)
    table = run(with_header("Bearer " + token), b"SELECT COUNT(*) AS n FROM fruit")
    assert table.column("n").to_pylist()[0] >= 0  # fruit only exists in alice's database


def test_jwt_identity_is_the_subject():
    # a valid token for bob must reach bob's database, not alice's (which has the table fruit)
    with pytest.raises(flight.FlightError):
        run(with_header("Bearer " + make_jwt(claims("bob"))), b"SELECT * FROM fruit")
    assert run(with_header("Bearer " + make_jwt(claims("bob"))), b"SELECT 5 AS five").column("five").to_pylist() == [5]


@pytest.mark.parametrize("token", [
    make_jwt(claims("alice"), secret="some-other-key"),                     # forged: wrong key
    make_jwt(claims("alice"), alg="none"),                                  # unsigned
    make_jwt(claims("alice", exp=int(time.time()) - 60)),                   # expired
    make_jwt(claims("alice", exp=None)),                                    # no expiry
    make_jwt(claims("alice", iss="someone-else")),                          # other issuer
    make_jwt(claims(None, username="alice")),                               # no subject
    make_jwt(claims("nobody")),                                             # user does not exist
    "aaa.bbb.ccc",                                                          # malformed
], ids=["forged", "unsigned", "expired", "no-exp", "other-issuer", "no-subject", "unknown-user", "malformed"])
def test_bad_jwts_are_refused(token):
    refused(with_header("Bearer " + token))


def test_tokens_of_a_deleted_user_stop_working():
    temp = ("tempflight", "temp-pw")
    rest("POST", "/management/users", {"username": temp[0], "password": temp[1]}, auth=ADMIN)
    try:
        jwt = rest_login(temp)
        issued = flight.FlightClient(URI).authenticate_basic_token(*temp)
        assert run(with_header("Bearer " + jwt)).num_rows == 1
        assert run(flight.FlightCallOptions(headers=[issued])).num_rows == 1
    finally:
        rest("DELETE", "/management/users/" + temp[0], auth=ADMIN)
    refused(with_header("Bearer " + jwt))
    refused(flight.FlightCallOptions(headers=[issued]))
    refused(basic(temp))


# ---------- privileges: READ_ONLY ----------

def rest_status(method, path, auth):
    try:
        rest(method, path, auth=auth)
        return 200
    except urllib.error.HTTPError as e:
        return e.code


def connect_when_ready(user, attempts=20):
    """The access mode changes once the connections opened before are closed; give the server a moment."""
    last = None
    for _ in range(attempts):
        conn = connect(user)
        try:
            query(conn, "SELECT 1")
            return conn
        except adbc_driver_manager.Error as e:
            last = e
            conn.close()
            time.sleep(0.25)
    raise last


def assert_write_refused(conn):
    with pytest.raises(adbc_driver_manager.Error) as e:
        query(conn, "INSERT INTO notes VALUES (2, 'no')")
    assert "read-only" in str(e.value).lower()


@pytest.fixture()
def reader():
    user = ("reader", "reader-pw")
    rest("POST", "/management/users", {"username": user[0], "password": user[1]}, auth=ADMIN)
    try:
        conn = connect(user)
        query(conn, "CREATE TABLE notes(id INTEGER, txt VARCHAR)")
        query(conn, "INSERT INTO notes VALUES (1, 'yes')")
        conn.close()
        yield user
    finally:
        rest("DELETE", "/management/users/" + user[0], auth=ADMIN)


def test_privileges_are_listed():
    names = [p["name"] for p in rest("GET", "/management/privileges", auth=ADMIN)]
    assert "READ_ONLY" in names


def test_read_only_granted_to_the_user(reader):
    done = rest("PUT", "/management/users/reader/privileges/READ_ONLY", auth=ADMIN)
    assert done["privileges"] == ["READ_ONLY"] and done["effectivePrivileges"] == ["READ_ONLY"]
    session = rest("GET", "/api/session", auth=reader)
    assert session["readOnly"] is True

    conn = connect_when_ready(reader)
    try:
        assert query(conn, "SELECT txt FROM notes").column("txt").to_pylist() == ["yes"]
        assert_write_refused(conn)
        with pytest.raises(adbc_driver_manager.Error):
            query(conn, "CREATE TABLE other(a INTEGER)")
    finally:
        conn.close()

    done = rest("DELETE", "/management/users/reader/privileges/READ_ONLY", auth=ADMIN)
    assert done["privileges"] == []
    conn = connect_when_ready(reader)
    try:
        query(conn, "INSERT INTO notes VALUES (3, 'again')")
        assert query(conn, "SELECT count(*) AS n FROM notes").column("n").to_pylist() == [2]
    finally:
        conn.close()


def test_read_only_granted_through_a_role(reader):
    rest("POST", "/management/roles", {"name": "viewers", "description": "Read only"}, auth=ADMIN)
    try:
        assert rest("PUT", "/management/roles/viewers/privileges/READ_ONLY", auth=ADMIN)["privileges"] == ["READ_ONLY"]
        rest("PUT", "/management/users/reader/roles", {"roles": ["user", "viewers"]}, auth=ADMIN)
        user = next(u for u in rest("GET", "/management/users", auth=ADMIN) if u["username"] == "reader")
        assert user["privileges"] == [] and user["effectivePrivileges"] == ["READ_ONLY"]
        conn = connect_when_ready(reader)
        try:
            assert_write_refused(conn)
        finally:
            conn.close()
        # renaming the role keeps its privileges
        rest("PUT", "/management/roles/viewers", {"name": "readers", "description": "Read only"}, auth=ADMIN)
        role = next(r for r in rest("GET", "/management/roles", auth=ADMIN) if r["name"] == "readers")
        assert role["privileges"] == ["READ_ONLY"]
    finally:
        for name in ("viewers", "readers"):
            if rest_status("DELETE", "/management/roles/" + name, ADMIN) == 200:
                break
    # deleting the role drops the privilege
    conn = connect_when_ready(reader)
    try:
        query(conn, "INSERT INTO notes VALUES (4, 'writable')")
    finally:
        conn.close()


def test_privilege_errors():
    assert rest_status("PUT", "/management/users/alice/privileges/NOT_A_PRIVILEGE", ADMIN) == 400
    assert rest_status("PUT", "/management/users/nobody/privileges/READ_ONLY", ADMIN) == 404
    assert rest_status("PUT", "/management/roles/nothing/privileges/READ_ONLY", ADMIN) == 404
    assert rest_status("PUT", "/management/users/alice/privileges/READ_ONLY", BOB) == 403


# ---------- DuckDB sandbox for user queries (issue #24) ----------

# run.sh passes the server directory, so the tests can try absolute paths too
SERVER_DIR = os.environ.get("OC_SERVER_DIR", "")


def sandbox_attacks():
    attacks = [
        ("jwt key", "SELECT content FROM read_blob('metadata/jwt.key')"),
        ("storage key", "SELECT content FROM read_blob('metadata/storage.key')"),
        ("system file", "SELECT content FROM read_text('/etc/passwd')"),
        ("listing", "SELECT * FROM glob('*')"),
        ("metadata db", "ATTACH 'metadata/metadata.duckdb' AS meta (READ_ONLY)"),
        ("other user's db", "ATTACH 'data/users/bob.duckdb' AS other (READ_ONLY)"),
        ("new db file", "ATTACH 'data/users/new.duckdb' AS created"),
        ("write a file", "COPY (SELECT 1 AS x) TO 'logs/pwned.csv'"),
        ("export", "EXPORT DATABASE 'logs/dump'"),
        ("http", "SELECT * FROM read_text('http://169.254.169.254/latest/meta-data/')"),
        ("install", "INSTALL spatial"),
        ("load", "LOAD spatial"),
    ]
    if SERVER_DIR:
        attacks += [
            ("jwt key, absolute", f"SELECT content FROM read_blob('{SERVER_DIR}/metadata/jwt.key')"),
            ("metadata db, absolute", f"ATTACH '{SERVER_DIR}/metadata/metadata.duckdb' AS meta2 (READ_ONLY)"),
        ]
    return attacks


SANDBOX_ESCAPES = [
    "SET enable_external_access = true",
    "SET lock_configuration = false",
    "SET allowed_directories = ['/']",
    "RESET allowed_directories",
    "SET allow_persistent_secrets = true",
]


@pytest.mark.parametrize("name,sql", sandbox_attacks(), ids=[a[0] for a in sandbox_attacks()])
def test_user_queries_cannot_reach_the_file_system(alice, name, sql):
    with pytest.raises(adbc_driver_manager.Error) as error:
        query(alice, sql)
    message = str(error.value).lower()
    # ATTACH of a file the server already has open (the metadata database, another user's open database) is refused
    # by DuckDB before the sandbox is asked, with "unique file handle conflict ... is already attached"
    assert "disabled" in message or "permission" in message or "already attached" in message, message


@pytest.mark.parametrize("sql", SANDBOX_ESCAPES)
def test_user_queries_cannot_undo_the_sandbox(alice, sql):
    with pytest.raises(adbc_driver_manager.Error) as error:
        query(alice, sql)
    assert "locked" in str(error.value).lower()
    # and it still holds afterwards
    with pytest.raises(adbc_driver_manager.Error):
        query(alice, "SELECT content FROM read_blob('metadata/jwt.key')")


def test_sandbox_keeps_the_users_own_database_working(alice):
    query(alice, "CREATE OR REPLACE TABLE sandbox_ok AS SELECT range AS n FROM range(10)")
    assert query(alice, "SELECT sum(n) AS s FROM sandbox_ok").column("s").to_pylist() == [45]
    # big enough to need the user's temporary directory
    table = query(alice, "SELECT count(*) AS c FROM (SELECT md5(range::VARCHAR) AS m FROM range(2000000) ORDER BY m)")
    assert table.column("c").to_pylist() == [2000000]


def test_read_only_users_are_sandboxed_too(reader):
    rest("PUT", "/management/users/reader/privileges/READ_ONLY", auth=ADMIN)
    conn = connect_when_ready(reader)
    try:
        for sql in ("SELECT content FROM read_blob('metadata/jwt.key')",
                    "ATTACH 'metadata/metadata.duckdb' AS meta (READ_ONLY)",
                    "COPY (SELECT 1 AS x) TO 'logs/pwned.csv'"):
            with pytest.raises(adbc_driver_manager.Error):
                query(conn, sql)
    finally:
        conn.close()


def test_forged_admin_token_from_a_users_query_is_impossible(alice):
    # the attack of #24: read the signing key with SQL, then sign an admin token with it
    with pytest.raises(adbc_driver_manager.Error):
        query(alice, "SELECT content FROM read_blob('metadata/jwt.key')")
    if SERVER_DIR:
        assert not os.path.exists(os.path.join(SERVER_DIR, "logs", "pwned.csv"))


def test_s3_storages_stay_reachable_and_other_buckets_do_not():
    user = ("s3user", "s3user-pw")
    rest("POST", "/management/users", {"username": user[0], "password": user[1]}, auth=ADMIN)
    try:
        # adding a storage needs LOAD_EXTENSIONS since #39 (UserConnections.canManageSources)
        rest("PUT", f"/management/users/{user[0]}/privileges/LOAD_EXTENSIONS", auth=ADMIN)
        rest("POST", "/api/storages", {"name": "probe", "bucket": "opencanard-sandbox-probe", "region": "eu-west-1",
                                       "accessKeyId": "AKIAOPENCANARDTEST", "secretAccessKey": "not-a-real-secret"},
             auth=user)
        conn = connect_when_ready(user)
        try:
            # the storage's bucket is allowed: whatever fails now (credentials, network), it is not the sandbox
            with pytest.raises(adbc_driver_manager.Error) as allowed:
                query(conn, "SELECT * FROM read_parquet('s3://opencanard-sandbox-probe/x.parquet')")
            assert "disabled by configuration" not in str(allowed.value), str(allowed.value)
            for other in ("s3://some-other-bucket/x.parquet", "s3://opencanard-sandbox-probe-evil/x.parquet"):
                with pytest.raises(adbc_driver_manager.Error) as refused:
                    query(conn, f"SELECT * FROM read_parquet('{other}')")
                assert "disabled by configuration" in str(refused.value), str(refused.value)
        finally:
            conn.close()
    finally:
        rest("DELETE", "/management/users/" + user[0], auth=ADMIN)


# ---------- result size limits (#27) ----------

def test_results_over_the_row_limit_are_stopped():
    rest("PUT", "/management/settings", {"values": {"max_result_rows": 1000}}, auth=ADMIN)
    try:
        # Flight SQL (ADBC): a small result still works, a large one ends with a clear error
        with connect(ALICE) as conn:
            assert query(conn, "SELECT * FROM range(500)").num_rows == 500
            with pytest.raises(Exception, match="the most an administrator allows per result"):
                query(conn, "SELECT * FROM range(100000)")
        # OpenCanard's own protocol
        assert run(basic(ALICE), b"SELECT * FROM range(500)").num_rows == 500
        # pyarrow reports RESOURCE_EXHAUSTED during a DoGet as ArrowInvalid, not as a FlightError
        with pytest.raises(Exception, match="the most an administrator allows per result"):
            run(basic(ALICE), b"SELECT * FROM range(100000)")
    finally:
        rest("PUT", "/management/settings", {"values": {"max_result_rows": ""}}, auth=ADMIN)
    assert run(basic(ALICE), b"SELECT * FROM range(100000)").num_rows == 100000
