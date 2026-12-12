# ANVIL two-laptop deployment guide (Phase 3A/3B)

This guide prepares the current relay and Local Agents for a private two-laptop demonstration. The relay and Agent bind defaults remain loopback (`127.0.0.1`). The relay uses port `8080`; the Local Agent uses port `8091`. Phase 3B push/pull remains explicit HTTP calls. Downloaded transactions are staged on Peer B and **are not applied to business tables**; Phase 3C is not implemented.

The current peer-A MySQL database and its three previously uploaded transactions are not reset by this setup. Keep Peer A's `__anvil_peer_state` identity and relay token. Peer B must use its own independently initialized MySQL database and peer ID; never copy Peer A's ANVIL metadata database to Peer B.

## 1. Plan the private LAN and certificate identity

Use a trusted/private network. Give Laptop A a stable private LAN IP (prefer a DHCP reservation), for example `192.168.1.10`; determine Laptop B's private IP, for example `192.168.1.20`. Pick one relay hostname or IP and use it consistently in the certificate SAN, firewall rule, and `ANVIL_RELAY_URL`. Do not use `localhost` or `127.0.0.1` in Peer B's relay URL: those addresses refer to Laptop B itself.

Create a self-signed PKCS#12 server keypair on Laptop A. Replace the sample address with the relay's actual stable address. `keytool` prompts for the keystore and private-key passwords; do not pass passwords on the command line.

```powershell
New-Item -ItemType Directory -Force 'C:\ANVIL\certs' | Out-Null
& "$env:JAVA_HOME\bin\keytool.exe" -genkeypair `
  -alias anvil-relay -keyalg RSA -keysize 3072 -validity 365 `
  -storetype PKCS12 -keystore 'C:\ANVIL\certs\relay.p12' `
  -dname 'CN=192.168.1.10' `
  -ext 'SAN=ip:192.168.1.10,dns:anvil-relay.local'
```

Export only the public certificate for distribution to Laptop B (and to Laptop A's Local Agent if it connects using the LAN address):

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -exportcert -rfc `
  -alias anvil-relay -keystore 'C:\ANVIL\certs\relay.p12' `
  -storetype PKCS12 -file 'C:\ANVIL\certs\relay-public.crt'
```

Compare the certificate fingerprint over a separate trusted channel before trusting it:

```powershell
& "$env:JAVA_HOME\bin\keytool.exe" -printcert -file 'C:\ANVIL\certs\relay-public.crt'
```

Copy `relay-public.crt` to both laptops using a trusted channel. Never copy `relay.p12` off Laptop A or put the private key, certificate files, or passwords in the repository. Import the public certificate into the Windows current-user root store so PowerShell/curl can verify it, and into the Java truststore used by Maven/the Local Agent so Java HTTPS can verify it:

```powershell
Import-Certificate -FilePath 'C:\ANVIL\certs\relay-public.crt' `
  -CertStoreLocation 'Cert:\CurrentUser\Root'
& "$env:JAVA_HOME\bin\keytool.exe" -importcert -noprompt -trustcacerts `
  -alias anvil-relay -file 'C:\ANVIL\certs\relay-public.crt' -cacerts
```

`-cacerts` changes the selected JDK's truststore and may require an elevated shell. Run `mvn -version` on each laptop and use the corresponding JDK's `keytool`; the Local Agent refuses remote plain HTTP and uses Java's default truststore. If the certificate is renewed or its SAN/address changes, verify the new fingerprint and update the truststores on both laptops.

## 2. Configure Laptop A as relay host

The relay defaults are already safe for a single machine: `ANVIL_SERVER_ADDRESS` defaults to `127.0.0.1` and `server.port` remains `8080`. To accept Laptop B on the private LAN, set the bind address to `0.0.0.0` (all interfaces) or, where supported, Laptop A's specific private IP. Keep the firewall scoped to Laptop B and the Private profile. Do not disable HTTPS enforcement or use remote HTTP.

Set the variables in the relay process environment. Load the two passwords from a local secret manager; do not place their values in a checked-in script:

```powershell
$env:ANVIL_SERVER_ADDRESS = '0.0.0.0'
$env:ANVIL_RELAY_ADMIN_TOKEN = '<load-private-admin-secret>'
$env:ANVIL_SERVER_SSL_ENABLED = 'true'
$env:ANVIL_SERVER_SSL_KEY_STORE = 'file:C:/ANVIL/certs/relay.p12'
$env:ANVIL_SERVER_SSL_KEY_STORE_TYPE = 'PKCS12'
$env:ANVIL_SERVER_SSL_KEY_STORE_PASSWORD = '<load-keystore-password>'
cd C:\path\to\anvil\backend
mvn spring-boot:run
```

The TLS variables map to Spring Boot's `server.ssl.*` settings. With TLS enabled, use `https://192.168.1.10:8080`; the relay filter continues to reject remote HTTP with `426`. Loopback HTTP remains available only when TLS is off for local development.

Open only the relay port from Laptop B. Run this in an elevated PowerShell on Laptop A, changing the peer address as needed:

```powershell
New-NetFirewallRule -DisplayName 'ANVIL Relay from Peer B' `
  -Direction Inbound -Action Allow -Protocol TCP -LocalPort 8080 `
  -RemoteAddress 192.168.1.20 -Profile Private
```

Do not create a Public-profile or `Any`-remote-address rule. Laptop B needs outbound access to Laptop A on TCP 8080; the Local Agent ports 8091 and MySQL ports do not need to be opened to the LAN.

Verify the certificate and HTTPS listener from Laptop B before starting sync:

```powershell
curl.exe --fail --show-error `
  'https://192.168.1.10:8080/api/health'
```

This checks certificate-chain and hostname/IP SAN validation without sending a peer token. An unauthenticated sync request should reach the relay and return `401`, not a TLS error:

```powershell
curl.exe -i `
  -H 'Content-Type: application/json' `
  --data '{"afterSequences":{}}' `
  'https://192.168.1.10:8080/sync/v1/download'
```

## 3. Keep Peer A and configure its Local Agent

Peer A's MySQL database, peer ID, relay token hash, and uploaded transactions already exist. Do not call peer registration again for A; registration would return `409`. Do not rotate A's token unless the old token is unavailable. If you intentionally rotate it, save the one-time returned token securely and update A's Agent configuration before the next push/pull.

Keep Peer A's MySQL URL, user, and password in that laptop's own environment. The Agent now accepts these per-machine variables while retaining its existing defaults:

- `ANVIL_MYSQL_URL` (default `jdbc:mysql://localhost:3306/anvil_db`)
- `ANVIL_MYSQL_USER` (default `anvil_user`)
- `ANVIL_MYSQL_PASSWORD` (default remains `root` for compatibility; set the real local secret explicitly)
- `ANVIL_RELAY_URL` (Peer A should use the relay LAN DNS/IP over HTTPS)
- `ANVIL_RELAY_PEER_TOKEN` (Peer A's already-issued token)

The Agent still binds to `127.0.0.1` by default and uses port `8091`; do not open it in Windows Firewall. Start it from `local-agent/` after loading the values from a secret store:

```powershell
$env:ANVIL_MYSQL_URL = 'jdbc:mysql://localhost:3306/anvil_db'
$env:ANVIL_MYSQL_USER = '<peer-a-database-user>'
$env:ANVIL_MYSQL_PASSWORD = '<load-peer-a-database-password>'
$env:ANVIL_RELAY_URL = 'https://192.168.1.10:8080'
$env:ANVIL_RELAY_PEER_TOKEN = '<load-peer-a-token>'
cd C:\path\to\anvil\local-agent
mvn spring-boot:run
```

Use the same SAN-matching hostname/IP for A's own Agent. It should not use HTTP just because the relay runs on the same laptop: the LAN address is a non-loopback request and is subject to HTTPS enforcement.

## 4. Set up Laptop B as a distinct peer

Install and start Laptop B's own MySQL Server and create/use its own database and database-scoped Agent account. Do not point B's `ANVIL_MYSQL_URL` at A's MySQL server. Start B's Local Agent once with its own MySQL settings and call `GET http://127.0.0.1:8091/local/api/peer/status` so it initializes its local ANVIL metadata. Then read B's persistent peer ID from B's own database:

```sql
SELECT peer_id FROM __anvil_peer_state WHERE singleton_id = 1;
```

With the certificate trusted by Windows, register that B-only ID over HTTPS from Laptop B. Load the existing relay administrator secret into the current shell from the secret manager:

```powershell
$peerBId = '<peer-b-peer-id-read-from-peer-b-mysql>'
$response = Invoke-RestMethod -Method Post `
  "https://192.168.1.10:8080/sync/v1/peers/register" `
  -Headers @{ 'X-ANVIL-RELAY-ADMIN' = $env:ANVIL_RELAY_ADMIN_TOKEN } `
  -ContentType 'application/json' `
  -Body (@{ peerId = $peerBId } | ConvertTo-Json)
$peerBToken = $response.token
```

Store the returned token in Laptop B's secure secret manager; the relay returns it only once and stores only its hash. Never reuse A's peer ID, MySQL database credentials, or token for B. If B was already registered, registration returns `409`; use its existing securely stored token or the admin rotation endpoint, then update B's secret configuration.

Start B's Agent with B's own MySQL settings and its own token:

```powershell
$env:ANVIL_MYSQL_URL = 'jdbc:mysql://localhost:3306/anvil_db'
$env:ANVIL_MYSQL_USER = '<peer-b-database-user>'
$env:ANVIL_MYSQL_PASSWORD = '<load-peer-b-database-password>'
$env:ANVIL_RELAY_URL = 'https://192.168.1.10:8080'
$env:ANVIL_RELAY_PEER_TOKEN = '<load-peer-b-token>'
cd C:\path\to\anvil\local-agent
mvn spring-boot:run
```

## 5. Verify upload and download/staging

On both laptops, inspect local sync state:

```powershell
Invoke-RestMethod 'http://127.0.0.1:8091/local/api/sync/status'
```

On A, call push. Since A's three transactions have already been uploaded, the expected response may be `UP_TO_DATE` with no pending transactions. This does not upload them a second time; retries of outstanding events use the same IDs and are relay-deduplicated.

```powershell
Invoke-RestMethod -Method Post 'http://127.0.0.1:8091/local/api/sync/push'
```

On B, pull the relay history. If A's three uploaded transactions are all unseen by B, the first page should stage those complete bundles. The response reports `stagedTransactions`, per-origin `nextSequences`, `hasMore`, and `appliedTransactions: 0`.

```powershell
Invoke-RestMethod -Method Post 'http://127.0.0.1:8091/local/api/sync/pull'
Invoke-RestMethod 'http://127.0.0.1:8091/local/api/sync/status'
```

If `hasMore` is true, call pull again. In B's own MySQL, inspect the staging counts and origin cursor:

```sql
SELECT peer_id, COUNT(*) AS staged_transactions
FROM __anvil_inbox_transactions
GROUP BY peer_id;

SELECT origin_peer_id, last_sequence
FROM __anvil_sync_watermark;
```

Confirm B's business tables were not changed by pull. Phase 3B only stages remote bundles; no conflict resolution or remote application occurs. If a test write is needed, use disposable test databases/peers and a scratch table, not A's existing database or its three uploaded transactions.

## 6. Restart, shutdown, and recovery

- Stop Maven-run Agents and relay with `Ctrl+C`; stop MySQL with its normal Windows service shutdown. Do not delete or recreate any MySQL database or relay H2 files.
- The central relay file is `backend/data/anvil-relay.mv.db` relative to the backend working directory. Always start the relay from the same `backend/` directory and protect/back up this file as sensitive data; it contains readable serialized row images. A backup should be taken while the relay is stopped or using a database-consistent backup method.
- Each Agent's peer ID, outbox, uploaded-through cursor, staged inbox bundles, and download watermarks persist in that laptop's MySQL database. Keep each laptop's database and its backup separate.
- Peer tokens and DB passwords are configuration secrets, not stored plaintext in the relay. Reload them from the secure secret manager into the process environment when restarting. Do not generate new peer IDs or rotate tokens just because a process restarted.
- If Laptop A or its relay is offline, local business work remains local; push/pull can be retried after the relay returns. Phase 3B has no automatic background scheduler.

## 7. Troubleshooting and limits

- `426`: remote request used HTTP; use the HTTPS relay URL. Do not weaken `RelayHttpsEnforcementFilter`.
- TLS hostname/IP error: ensure the URL exactly matches a SAN in the certificate, verify the public certificate fingerprint, and import it into both the Windows store used by PowerShell and the Java truststore used by Maven.
- TLS trust error in Java only: check `mvn -version` and import the relay public certificate into that JDK's `cacerts`; restarting the Local Agent reloads its default Java truststore.
- Connection timeout/refused: confirm A's private IP, `ANVIL_SERVER_ADDRESS`, port 8080, Private firewall profile, B's allowed source IP, and that the relay process is running.
- `401`: check that B is using its own current token and that token rotation (if any) was updated on that same Agent. Never paste tokens into logs or issue reports.
- `409` on upload: inspect A's local `/local/api/sync/status` and relay logs for the sequence/conflict issue; do not reset relay H2 or local ANVIL metadata.
- `relayConfigured: false`: check `ANVIL_RELAY_URL` and `ANVIL_RELAY_PEER_TOKEN`; a non-loopback HTTP relay URL is deliberately rejected by the Local Agent.
- `LOCAL_DATABASE_UNAVAILABLE`: check that the Agent points to its own local MySQL instance and that its database-scoped user can access ANVIL metadata.

This guide documents a deployment procedure only. No second laptop has been tested. The relay stores readable event payloads, does not provide end-to-end confidentiality, and is not an authoritative business database. Phase 3C application, inbox applied-event deduplication, and general convergence remain unimplemented.
