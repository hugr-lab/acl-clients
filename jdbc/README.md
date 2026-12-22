# duckdb-acl JDBC driver

`jdbc:acl://host:port` connects to a duckdb-acl node's Flight SQL door, or to the platform's front. It signs the user
in, then opens the connection through Apache Arrow's Flight SQL JDBC driver with the token it obtained. The jar also has
`AclPool`, a service's pool whose connections act for its users.

How to use it: [the JDBC driver](../docs/jdbc.md), [a service's pool](../docs/pools.md), [signing in](../docs/sign-in.md).
This page is how to build and release it.

## Build and test

It needs Java 17 and Maven, or just Docker:

```sh
mvn package                                   # target/acl-jdbc-<version>-all.jar
docker run --rm -v acl-m2:/root/.m2 -v "$PWD":/src -w /src maven:3-eclipse-temurin-17 mvn -B package
```

The unit tests run against an in-process fake IdP, covering every flow, refresh, the cache and PKCE
verification. `../dev/jdbc-e2e.sh` runs the end-to-end tests against the dev node and Keycloak:

- a browser sign-in, with Keycloak's login form filled in by the test;
- a device sign-in;
- the password sign-in and its refusal;
- tenant-sliced reads.

With `ACL_METADATA=1 ../dev/node.sh` and `ACL_E2E_METADATA=1 ../dev/jdbc-e2e.sh`, `LiveMetadataE2ETest`
reads the whole tree as an ordinary role (types, functions, keys, catalogs, modes) and writes what it
saw to `target/metadata-dump.txt`.

`DuckTypes`, `AclStruct` and parts of `AclDatabaseMetaData` / `MetadataSql` are adapted from
duckdb-java (MIT); see [`THIRD-PARTY.md`](THIRD-PARTY.md), shipped in the jar as
`META-INF/THIRD-PARTY.md` (CI checks both jars).

The `Forwarding*` bases and `UnsupportedResultSet` are generated from the JDK's `java.sql` interfaces
by `tools/GenForwarding.java` - regenerate rather than edit them. From `jdbc/`, on JDK 17:

```sh
docker run --rm -v "$PWD/tools":/w -w /w eclipse-temurin:17 bash -c "java GenForwarding.java"
cp tools/out/*.java src/main/java/io/github/hugrlab/acl/jdbc/ && rm -rf tools/out
```

CI regenerates them on JDK 17 and fails when any of the eight files differs.

Arrow's memory layer needs `--add-opens=java.base/java.nio=ALL-UNNAMED` on Java 17+. The build sets
it for the tests; a host application (DBeaver) sets it in its JVM options.

## Releasing

Push a tag `v<major>.<minor>.<patch>` (for example `v0.1.0`). `.github/workflows/release.yml` then:

1. takes the version from the tag and runs the tests;
2. creates the GitHub release with `acl-jdbc-<version>-all.jar` (the one jar DBeaver loads) and its
   `.sha256`;
3. publishes `io.github.hugr-lab:acl-jdbc:<version>` to **Maven Central**. The published artifacts
   are the jar with its dependencies in the pom, the `all` classifier, sources and javadoc, all
   signed. A job of its own, which ends when Central has accepted and validated them: Central then
   publishes them in its own time, and nothing else waits for it.

A release that stopped half way is finished for the same tag, from its sources: `gh workflow run release.yml
-f tag=v<major>.<minor>.<patch>`. What is already out (the release and its driver, a Go tag, a wheel on PyPI) is
kept; Maven Central is left alone unless `-f central=true` asks for it, since it accepts a version once.

The Central step runs only once the repository sees four secrets, and says it was skipped until then:

- `MAVEN_USERNAME` / `MAVEN_PASSWORD` (the organization's): a user token from central.sonatype.com, whose
  account has verified the namespace `io.github.hugr-lab` (via the GitHub organization);
- `GPG_PRIVATE_KEY`: an armored private key whose public half is on a keyserver
  (`keys.openpgp.org`);
- `GPG_PASSPHRASE`: that key's passphrase.

The signing key (2026-12-08) is `hugr-lab releases (Maven Central signing)`, RSA 4096, sign only, fingerprint
`AE3D 7257 F4FA 2848 A5EF  A042 56AC 9F6F 979E 19EC`, expiring 2028-12-08; its public half is on keyserver.ubuntu.com
and keys.openpgp.org. The two GPG secrets are this repository's, and the private key is kept nowhere else - to rotate,
make a new key, send its public half to both keyservers and replace the two secrets (an artifact already on Central
keeps the signature it was published with).

Once the driver is on Central, DBeaver can add it by its Maven coordinates (Driver Manager →
Libraries → Add Artifact) and offers updates by itself.
