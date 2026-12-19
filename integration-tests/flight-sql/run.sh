#!/usr/bin/env bash
# Starts a throwaway OpenCanard server from the built distribution, creates two users and runs the Flight SQL
# integration tests against it: ADBC (Python), the Apache Arrow Flight SQL JDBC driver, and OpenCanard's own JDBC
# driver (to check the original protocol still works).
#
# Needs: `mvn package` done, Java 17+, Python 3 with
#   pip install adbc-driver-flightsql adbc-driver-manager pyarrow pytest
# and, for the TLS tests (skipped when missing), nginx and openssl (the native TLS test #10 needs only openssl).
# Ports 8815 (Flight) and 8084 (REST) must be free.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/../.." && pwd)"
START_SH="$(find "$ROOT/opencanard-server/target" -path '*/bin/start.sh' | head -1)"
if [ -z "$START_SH" ]; then
	echo "No server distribution found: run 'mvn package' first" >&2
	exit 1
fi
DIST="$(dirname "$(dirname "$START_SH")")"

WORK="$(mktemp -d)"
cp -r "$DIST" "$WORK/opencanard"
SERVER="$WORK/opencanard"
mkdir -p "$SERVER/logs"
echo "Server copied to $SERVER"

export OPENCANARD_ADMIN_USER=admin
export OPENCANARD_ADMIN_PASSWORD=admin-pw
# The test users have short passwords (bob-pw), and every failed sign-in below comes from 127.0.0.1 (#26)
printf '%s\n' password.min.length=6 auth.max.failures.per.address=0 >>"$SERVER/conf/opencanard.properties"
chmod +x "$SERVER/bin/start.sh"
"$SERVER/bin/start.sh" >"$SERVER/logs/stdout.log" 2>&1 &
SERVER_PID=$!
cleanup() {
	kill "$SERVER_PID" 2>/dev/null || true
	wait "$SERVER_PID" 2>/dev/null || true
	echo "Server log: $SERVER/logs"
}
trap cleanup EXIT

REST=http://localhost:8084
for _ in $(seq 1 90); do
	if curl -sf -o /dev/null -X POST "$REST/api/login" -H 'Content-Type: application/json' \
		-d '{"username":"admin","password":"admin-pw"}'; then
		break
	fi
	if ! kill -0 "$SERVER_PID" 2>/dev/null; then
		echo "The server stopped while starting:" >&2
		tail -50 "$SERVER/logs/stdout.log" >&2
		exit 1
	fi
	sleep 1
done
echo "Server is up"

for user in alice bob; do
	curl -sf -X POST "$REST/management/users" -u admin:admin-pw -H 'Content-Type: application/json' \
		-d "{\"username\":\"$user\",\"password\":\"$user-pw\",\"role\":\"user\"}"
	echo
done

echo "== Users and roles (REST)"
expect() { # expect <http status> <curl args...>
	local want=$1 got
	shift
	got="$(curl -s -o /tmp/oc-body -w '%{http_code}' "$@")"
	if [ "$got" != "$want" ]; then
		echo "Expected HTTP $want, got $got for: $*" >&2
		cat /tmp/oc-body >&2
		exit 1
	fi
}
JSON=(-H 'Content-Type: application/json')
ADM=(-u admin:admin-pw)
expect 201 -X POST "$REST/management/roles" "${ADM[@]}" "${JSON[@]}" -d '{"name":"analyst","description":"Reports"}'
expect 409 -X POST "$REST/management/roles" "${ADM[@]}" "${JSON[@]}" -d '{"name":"analyst"}'
expect 200 -X PUT "$REST/management/users/bob/roles" "${ADM[@]}" "${JSON[@]}" -d '{"roles":["user","analyst"]}'
expect 200 -X PUT "$REST/management/roles/analyst" "${ADM[@]}" "${JSON[@]}" -d '{"name":"analysts","description":"Reports"}'
expect 200 "$REST/management/users" "${ADM[@]}"
grep -q '"analysts"' /tmp/oc-body
expect 400 -X DELETE "$REST/management/roles/admin" "${ADM[@]}"
expect 400 -X PUT "$REST/management/roles/user" "${ADM[@]}" "${JSON[@]}" -d '{"name":"members"}'
expect 400 -X PUT "$REST/management/users/admin/roles" "${ADM[@]}" "${JSON[@]}" -d '{"roles":["user"]}'
expect 400 -X DELETE "$REST/management/users/admin" "${ADM[@]}"
expect 403 "$REST/management/roles" -u bob:bob-pw
expect 403 -X DELETE "$REST/management/users/alice" -u bob:bob-pw
# only an admin can stop the server (#19)
expect 403 -X POST "$REST/management/shutdown" -u bob:bob-pw
expect 200 -X DELETE "$REST/management/roles/analysts" "${ADM[@]}"
# a second admin cannot delete the built-in admin user either
expect 201 -X POST "$REST/management/users" "${ADM[@]}" "${JSON[@]}" -d '{"username":"admin2","password":"admin2-pw","roles":["admin"]}'
expect 400 -X DELETE "$REST/management/users/admin" -u admin2:admin2-pw
expect 400 -X DELETE "$REST/management/users/admin2" -u admin2:admin2-pw
test -n "$(find "$SERVER" -name admin2.duckdb)"
expect 200 -X DELETE "$REST/management/users/admin2" "${ADM[@]}"
test -z "$(find "$SERVER" -name admin2.duckdb)"
expect 401 "$REST/management/roles" -u admin2:admin2-pw
echo "Users and roles checks passed"

echo "== Brute-force protection and password policy (#26)"
expect 400 -X POST "$REST/management/users" "${ADM[@]}" "${JSON[@]}" -d '{"username":"shorty","password":"short"}'
expect 400 -X POST "$REST/management/users" "${ADM[@]}" "${JSON[@]}" -d '{"username":"shorty","password":"admin-pw"}'
expect 201 -X POST "$REST/management/users" "${ADM[@]}" "${JSON[@]}" -d '{"username":"lockme","password":"lockme-pw"}'
for _ in 1 2 3 4 5; do
	expect 401 -X POST "$REST/api/login" "${JSON[@]}" -d '{"username":"lockme","password":"wrong-pw"}'
done
# locked: even the right password is refused, on REST (429 + Retry-After) and on the Flight port
expect 429 -X POST "$REST/api/login" "${JSON[@]}" -d '{"username":"lockme","password":"lockme-pw"}'
grep -q 'Too many failed sign-ins' /tmp/oc-body
test -n "$(curl -s -o /dev/null -D - -X POST "$REST/api/login" "${JSON[@]}" \
	-d '{"username":"lockme","password":"lockme-pw"}' | grep -i '^retry-after:')"
expect 429 "$REST/api/session" -u lockme:lockme-pw
python3 - <<'PY'
import base64, pyarrow.flight as flight
client = flight.FlightClient("grpc://localhost:8815")
auth = base64.b64encode(b"lockme:lockme-pw").decode()
options = flight.FlightCallOptions(headers=[(b"authorization", f"Basic {auth}".encode())])
try:
    client.get_flight_info(flight.FlightDescriptor.for_command(b"SELECT 1"), options)
    raise SystemExit("a locked user signed in on the Flight port")
except flight.FlightUnauthenticatedError as e:
    assert "Too many failed sign-ins" in str(e), e
PY
# other users are not affected
expect 200 -X POST "$REST/api/login" "${JSON[@]}" -d '{"username":"alice","password":"alice-pw"}'
grep -q 'failed sign-in for .lockme.' "$SERVER/logs/opencanard.log"
if grep -q 'wrong-pw' "$SERVER/logs/opencanard.log"; then echo "A password was logged" >&2; exit 1; fi
expect 200 -X DELETE "$REST/management/users/lockme" "${ADM[@]}"
echo "Brute-force checks passed"

echo "== JWT signing key (#12)"
test -f "$SERVER/metadata/jwt.key"
if [ "$(uname)" != "Darwin" ]; then test "$(stat -c %a "$SERVER/metadata/jwt.key")" = 600; fi
TOKEN="$(curl -sf -X POST "$REST/api/login" "${JSON[@]}" -d '{"username":"admin","password":"admin-pw"}' |
	python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"
expect 200 "$REST/management/users" -H "Authorization: Bearer $TOKEN"
# a well-formed admin token signed with the secret older versions had in their source must be refused
FORGED="$(python3 - <<'PY'
import base64, hashlib, hmac, json, time
b64 = lambda b: base64.urlsafe_b64encode(b).rstrip(b"=").decode()
now = int(time.time())
head = b64(json.dumps({"alg": "HS256", "typ": "JWT"}).encode())
body = b64(json.dumps({"iss": "opencanard", "sub": "admin", "username": "admin", "roles": ["admin"],
                       "iat": now, "exp": now + 3600}).encode())
sig = hmac.new(b"your-super-secret-key-change-this", f"{head}.{body}".encode(), hashlib.sha256).digest()
print(f"{head}.{body}.{b64(sig)}")
PY
)"
expect 401 "$REST/management/users" -H "Authorization: Bearer $FORGED"
echo "JWT checks passed"

echo "== ADBC (Python)"
# the Python tests sign their own JWTs with the key the server generated
export OC_JWT_SECRET="$(cat "$SERVER/metadata/jwt.key")"
# the sandbox tests (#24) try absolute paths inside the server directory
export OC_SERVER_DIR="$SERVER"
python3 -m pytest -q "$HERE/test_flight_sql.py"

echo "== Apache Arrow Flight SQL JDBC driver"
java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$SERVER/lib/external/*" \
	"$HERE/FlightSqlJdbcCheck.java" localhost:8815 bob bob-pw

echo "== OpenCanard JDBC driver (original protocol)"
DRIVER_JAR="$(ls "$ROOT"/opencanard-jdbc-driver/target/opencanard-jdbc-driver-*-all.jar | head -1)"
OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$DRIVER_JAR" io.opencanard.driver.jdbc.OpenCanardJdbcClient \
	jdbc:opencanard://localhost:8815 alice alice-pw "SELECT 4242 AS legacy" 2>&1)"
echo "$OUT"
grep -q 4242 <<<"$OUT"
java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$DRIVER_JAR" "$HERE/OpenCanardJdbcCheck.java" \
	jdbc:opencanard://localhost:8815 alice alice-pw

echo "== TLS through an nginx reverse proxy (docs/authentication.md#tls)"
if ! command -v nginx >/dev/null 2>&1 || ! command -v openssl >/dev/null 2>&1; then
	if [ "${OC_REQUIRE_TLS_TEST:-0}" = 1 ]; then
		echo "nginx and openssl are required for the TLS test" >&2
		exit 1
	fi
	echo "nginx or openssl not installed: TLS test skipped"
else
	NG="$WORK/nginx"
	mkdir -p "$NG/logs" "$NG/tmp"
	openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost \
		-addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
		-keyout "$NG/key.pem" -out "$NG/cert.pem" 2>/dev/null
	cat >"$NG/nginx.conf" <<NGINX
pid $NG/nginx.pid;
error_log $NG/logs/error.log;
events {}
http {
    access_log $NG/logs/access.log;
    client_body_temp_path $NG/tmp/body;
    proxy_temp_path $NG/tmp/proxy;
    fastcgi_temp_path $NG/tmp/fastcgi;
    uwsgi_temp_path $NG/tmp/uwsgi;
    scgi_temp_path $NG/tmp/scgi;
    server {
        listen 127.0.0.1:8816 ssl http2;
        ssl_certificate $NG/cert.pem;
        ssl_certificate_key $NG/key.pem;
        client_max_body_size 0;
        grpc_read_timeout 1h;
        grpc_send_timeout 1h;
        location / { grpc_pass grpc://127.0.0.1:8815; }
    }
    server {
        listen 127.0.0.1:8443 ssl;
        ssl_certificate $NG/cert.pem;
        ssl_certificate_key $NG/key.pem;
        location / {
            proxy_pass http://127.0.0.1:8084;
            proxy_set_header Host \$host;
            proxy_set_header X-Forwarded-Proto https;
        }
    }
}
NGINX
	nginx -p "$NG" -c "$NG/nginx.conf"
	trap 'nginx -p "$NG" -c "$NG/nginx.conf" -s stop 2>/dev/null || true; cleanup' EXIT
	sleep 1

	# REST API and console over HTTPS
	curl -sf --cacert "$NG/cert.pem" -o /dev/null https://localhost:8443/opencanard-console/
	test "$(curl -s -o /dev/null -w '%{http_code}' --cacert "$NG/cert.pem" -X POST https://localhost:8443/api/login \
		"${JSON[@]}" -d '{"username":"alice","password":"alice-pw"}')" = 200

	# ADBC Flight SQL over gRPC+TLS, trusting the self-signed certificate
	OC_TLS_CERT="$NG/cert.pem" python3 - <<'PY'
import os
import adbc_driver_flightsql.dbapi as flight_sql
pem = open(os.environ["OC_TLS_CERT"]).read()
with flight_sql.connect("grpc+tls://localhost:8816", autocommit=True,
                        db_kwargs={"username": "alice", "password": "alice-pw",
                                   "adbc.flight.sql.client_option.tls_root_certs": pem}) as conn:
    with conn.cursor() as cur:
        cur.execute("SELECT 8816 AS tls")
        assert cur.fetch_arrow_table().column("tls").to_pylist() == [8816]
# without trusting the certificate the connection must fail
try:
    with flight_sql.connect("grpc+tls://localhost:8816", autocommit=True,
                            db_kwargs={"username": "alice", "password": "alice-pw"}) as conn:
        with conn.cursor() as cur:
            cur.execute("SELECT 1")
    raise SystemExit("an untrusted certificate was accepted")
except SystemExit:
    raise
except Exception:
    pass
print("ADBC over TLS: ok")
PY

	# OpenCanard JDBC driver over TLS
	OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$DRIVER_JAR" io.opencanard.driver.jdbc.OpenCanardJdbcClient \
		"jdbc:opencanard://localhost:8816/?useEncryption=true&tlsRootCerts=$NG/cert.pem" alice alice-pw \
		"SELECT 4343 AS tls" 2>&1)"
	echo "$OUT"
	grep -q 4343 <<<"$OUT"
	echo "TLS checks passed"
fi

echo "== Native TLS on both ports (#10)"
if ! command -v openssl >/dev/null 2>&1; then
	if [ "${OC_REQUIRE_TLS_TEST:-0}" = 1 ]; then
		echo "openssl is required for the native TLS test" >&2
		exit 1
	fi
	echo "openssl not installed: native TLS test skipped"
else
	# stop nginx from the previous test (it would proxy plain gRPC to a port that now speaks TLS)
	if [ -n "${NG:-}" ]; then nginx -p "$NG" -c "$NG/nginx.conf" -s stop 2>/dev/null || true; fi
	trap cleanup EXIT

	TLS="$SERVER/conf/tls"
	mkdir -p "$TLS"
	# server certificate, and a private CA with one client certificate for mutual TLS
	openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=localhost \
		-addext "subjectAltName=DNS:localhost,IP:127.0.0.1" \
		-keyout "$TLS/server-key.pem" -out "$TLS/server-cert.pem" 2>/dev/null
	openssl req -x509 -newkey rsa:2048 -nodes -days 2 -subj /CN=opencanard-test-ca \
		-keyout "$TLS/ca-key.pem" -out "$TLS/ca.pem" 2>/dev/null
	openssl req -newkey rsa:2048 -nodes -subj /CN=alice -keyout "$TLS/client-key.pem" -out "$TLS/client.csr" 2>/dev/null
	openssl x509 -req -in "$TLS/client.csr" -CA "$TLS/ca.pem" -CAkey "$TLS/ca-key.pem" -CAcreateserial -days 2 \
		-out "$TLS/client-cert.pem" 2>/dev/null
	PROPS="$SERVER/conf/opencanard.properties"
	cp "$PROPS" "$PROPS.plain"

	stop_server() {
		kill "$SERVER_PID" 2>/dev/null || true
		wait "$SERVER_PID" 2>/dev/null || true
		for _ in $(seq 1 30); do # both ports free again
			if ! (exec 3<>/dev/tcp/127.0.0.1/8084) 2>/dev/null && ! (exec 3<>/dev/tcp/127.0.0.1/8815) 2>/dev/null; then
				return
			fi
			sleep 1
		done
	}
	start_server() { # start_server <extra properties...>
		cp "$PROPS.plain" "$PROPS"
		printf '%s\n' "$@" >>"$PROPS"
		"$SERVER/bin/start.sh" >"$SERVER/logs/stdout.log" 2>&1 &
		SERVER_PID=$!
	}
	wait_https() {
		for _ in $(seq 1 90); do
			if curl -sf --cacert "$TLS/server-cert.pem" -o /dev/null -X POST https://localhost:8084/api/login \
				"${JSON[@]}" -d '{"username":"alice","password":"alice-pw"}'; then
				return
			fi
			if ! kill -0 "$SERVER_PID" 2>/dev/null; then
				echo "The server stopped while starting with TLS:" >&2
				tail -50 "$SERVER/logs/stdout.log" >&2
				exit 1
			fi
			sleep 1
		done
		echo "The server did not answer over HTTPS" >&2
		tail -50 "$SERVER/logs/stdout.log" >&2
		exit 1
	}

	# --- a TLS setting that cannot work stops the server at startup, with a clear message
	stop_server
	start_server tls.enabled=true tls.certFile=tls/missing.pem tls.keyFile=tls/server-key.pem
	for _ in $(seq 1 60); do kill -0 "$SERVER_PID" 2>/dev/null || break; sleep 1; done
	if kill -0 "$SERVER_PID" 2>/dev/null; then
		echo "The server started although tls.certFile does not exist" >&2
		exit 1
	fi
	grep -q "tls.certFile: file not found" "$SERVER/logs/stdout.log" "$SERVER"/logs/*.log
	start_server tls.enabled=true tls.certFile=tls/ca.pem tls.keyFile=tls/server-key.pem
	for _ in $(seq 1 60); do kill -0 "$SERVER_PID" 2>/dev/null || break; sleep 1; done
	if kill -0 "$SERVER_PID" 2>/dev/null; then
		echo "The server started with a key that does not match its certificate" >&2
		exit 1
	fi
	grep -q "does not belong to the first certificate" "$SERVER/logs/stdout.log" "$SERVER"/logs/*.log
	echo "Invalid TLS settings stop the server: ok"

	# --- TLS on both ports, relative paths (resolved against conf/)
	start_server tls.enabled=true tls.certFile=tls/server-cert.pem tls.keyFile=tls/server-key.pem
	wait_https

	# REST API and console over HTTPS; plain HTTP on the same port does not work any more
	curl -sf --cacert "$TLS/server-cert.pem" -o /dev/null https://localhost:8084/opencanard-console/
	curl -sf --cacert "$TLS/server-cert.pem" -o /dev/null https://localhost:8084/health
	test "$(curl -s -o /dev/null -w '%{http_code}' -X POST http://localhost:8084/api/login "${JSON[@]}" \
		-d '{"username":"alice","password":"alice-pw"}' || true)" != 200
	# an untrusted certificate is refused by curl
	if curl -sf -o /dev/null https://localhost:8084/health 2>/dev/null; then
		echo "curl accepted the self-signed certificate without --cacert" >&2
		exit 1
	fi

	# ADBC directly on the Flight port with grpc+tls://; plain grpc:// must fail
	OC_TLS_CERT="$TLS/server-cert.pem" python3 - <<'PY'
import os
import adbc_driver_flightsql.dbapi as flight_sql
pem = open(os.environ["OC_TLS_CERT"]).read()
creds = {"username": "alice", "password": "alice-pw"}
with flight_sql.connect("grpc+tls://localhost:8815", autocommit=True,
                        db_kwargs={**creds, "adbc.flight.sql.client_option.tls_root_certs": pem}) as conn:
    with conn.cursor() as cur:
        cur.execute("SELECT 8815 AS native_tls")
        assert cur.fetch_arrow_table().column("native_tls").to_pylist() == [8815]
for uri, kwargs in (("grpc://localhost:8815", {}), ("grpc+tls://localhost:8815", {})):
    try:
        with flight_sql.connect(uri, autocommit=True, db_kwargs={**creds, **kwargs}) as conn:
            with conn.cursor() as cur:
                cur.execute("SELECT 1")
        raise SystemExit(f"{uri} without the CA was accepted")
    except SystemExit:
        raise
    except Exception:
        pass
print("ADBC with native TLS: ok")
PY

	# Arrow Flight SQL JDBC driver, OpenCanard JDBC driver and the OpenCanardClient test client
	OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$DRIVER_JAR" io.opencanard.driver.jdbc.OpenCanardJdbcClient \
		"jdbc:opencanard://localhost:8815/?useEncryption=true&tlsRootCerts=$TLS/server-cert.pem" alice alice-pw \
		"SELECT 4444 AS native_tls" 2>&1)"
	echo "$OUT"
	grep -q 4444 <<<"$OUT"
	OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$SERVER/lib/*:$SERVER/lib/external/*" \
		io.opencanard.client.OpenCanardClient --tls-root-certs "$TLS/server-cert.pem" \
		basic alice alice-pw "SELECT 4545 AS native_tls" 2>&1)"
	echo "$OUT"
	grep -q 4545 <<<"$OUT"
	echo "Native TLS checks passed"

	# --- mutual TLS on the Flight port: a client certificate signed by tls.clientCaFile is required
	stop_server
	start_server tls.enabled=true tls.certFile=tls/server-cert.pem tls.keyFile=tls/server-key.pem \
		tls.clientCaFile=tls/ca.pem
	wait_https # the REST port does not ask for a client certificate

	OC_TLS="$TLS" python3 - <<'PY'
import os
import adbc_driver_flightsql.dbapi as flight_sql
d = os.environ["OC_TLS"]
read = lambda f: open(os.path.join(d, f)).read()
base = {"username": "alice", "password": "alice-pw",
        "adbc.flight.sql.client_option.tls_root_certs": read("server-cert.pem")}
mtls = {**base, "adbc.flight.sql.client_option.mtls_cert_chain": read("client-cert.pem"),
        "adbc.flight.sql.client_option.mtls_private_key": read("client-key.pem")}
with flight_sql.connect("grpc+tls://localhost:8815", autocommit=True, db_kwargs=mtls) as conn:
    with conn.cursor() as cur:
        cur.execute("SELECT 8817 AS mtls")
        assert cur.fetch_arrow_table().column("mtls").to_pylist() == [8817]
try:
    with flight_sql.connect("grpc+tls://localhost:8815", autocommit=True, db_kwargs=base) as conn:
        with conn.cursor() as cur:
            cur.execute("SELECT 1")
    raise SystemExit("a client without a certificate was accepted")
except SystemExit:
    raise
except Exception:
    pass
print("ADBC with mutual TLS: ok")
PY

	OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$DRIVER_JAR" io.opencanard.driver.jdbc.OpenCanardJdbcClient \
		"jdbc:opencanard://localhost:8815/?useEncryption=true&tlsRootCerts=$TLS/server-cert.pem&clientCertificate=$TLS/client-cert.pem&clientKey=$TLS/client-key.pem" \
		alice alice-pw "SELECT 4646 AS mtls" 2>&1)"
	echo "$OUT"
	grep -q 4646 <<<"$OUT"
	OUT="$(java --add-opens=java.base/java.nio=ALL-UNNAMED -cp "$SERVER/lib/*:$SERVER/lib/external/*" \
		io.opencanard.client.OpenCanardClient --tls-root-certs "$TLS/server-cert.pem" \
		--client-cert "$TLS/client-cert.pem" --client-key "$TLS/client-key.pem" \
		basic alice alice-pw "SELECT 4747 AS mtls" 2>&1)"
	echo "$OUT"
	grep -q 4747 <<<"$OUT"
	echo "Mutual TLS checks passed"
fi

echo "All Flight SQL integration tests passed"
