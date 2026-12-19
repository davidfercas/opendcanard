# Security policy

## Supported versions

OpenCanard is before 1.0: only the latest minor release gets security fixes. Upgrade to it before reporting a
problem, if you can.

| Version | Security fixes |
| --- | --- |
| 0.2.x | yes |
| 0.1.x | no: upgrade to 0.2 |
| `main` | yes, until the next release |

## Reporting a vulnerability

**Do not open a public issue, discussion or pull request for a vulnerability.**

Report it privately through GitHub: on the repository's **Security** tab, choose **Report a vulnerability**
(<https://github.com/davidfercas/opendcanard/security/advisories/new>). If that button is not there, open an issue
that only asks the maintainer for a private contact, with no details of the problem.

Please include:

- the OpenCanard version (or commit) and how it is deployed (Docker, systemd, TLS or reverse proxy);
- what an attacker needs (network access only, any signed-in user, a read-only user, an admin);
- the steps or a script to reproduce it, and what happens;
- what it gives the attacker: someone else's data, the server's files or keys, running code, a crash.

You will get an answer within 7 days. Once the problem is confirmed, a fix is prepared in a private fork, released,
and the advisory published with credit to you, unless you prefer otherwise. Please give us 90 days, or until the
fix is released, before disclosing it.

## Scope

In scope: the server (Arrow Flight, Flight SQL, the REST API and the web console), the OpenCanard JDBC driver and
the DBeaver plugin, the start scripts, the Docker image and the systemd unit of this repository.

Out of scope: vulnerabilities in DuckDB, Apache Arrow, Javalin or another dependency that OpenCanard does not make
worse (report them upstream; we update the dependency), attacks that need the host's root account or the server's
own files (`metadata/`, `conf/`), denial of service from a signed-in user within the resource limits an admin set,
and anything that relies on a setting the docs warn against (`admin.database=metadata`, TLS off on an untrusted
network).

The trust model, what the sandbox guarantees and where the keys live are described in
[docs/security.md](docs/security.md).
