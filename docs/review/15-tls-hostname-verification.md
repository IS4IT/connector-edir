# 15 — TLS hostname verification (api-all 2.1.7) — verdict

Verification of the `99-summary.md` skeptic-pass item marked *"Kept, but flagged as unverified"*:
> "Apache Directory API 2.1.7's `LdapNetworkConnection.addSslFilter()` never sets `endpointIdentificationAlgorithm`, so even `allowUntrustedSsl=false` accepts any certificate from any trusted CA for the eDirectory host — TLS hostname verification is never performed."

All artifacts were read locally from `~/.m2` (`api-all-2.1.7-sources.jar`, `mina-core-2.2.9-sources.jar`) and from the Temurin 17.0.20.1 `src.zip`. No code was executed.

## Verdict

**CONFIRMED.** Hostname verification is never performed on any path — LDAPS or StartTLS, `allowUntrustedSsl` true or false. With `allowUntrustedSsl=false` the peer certificate is chain-validated against the JVM trust store (validity dates, algorithm constraints, chain to a trusted anchor) but its subject/SAN is never compared to the configured host, so a certificate for *any* subject issued by *any* anchor in the JVM trust store is accepted for the eDirectory host.

## Evidence

Four independent layers, each necessary to the conclusion.

### 1. Apache Directory API 2.1.7 never sets endpoint identification

`api-all-2.1.7-sources.jar` — `org/apache/directory/ldap/client/api/LdapNetworkConnection.java`, `private void addSslFilter()` (called from `createConnector()` at :559-562 when `config.isUseSsl()`, and from `startTls()` at :4959, which `connect()` itself invokes when `config.isUseTls()` at :1023-1026):

```java
5002:     private void addSslFilter() throws LdapException
5003:     {
5004:         try
5005:         {
5006:             SSLContext sslContext = SSLContext.getInstance( config.getSslProtocol() );
5008:             sslContext.init( config.getKeyManagers(), config.getTrustManagers(), config.getSecureRandom() );
5010:             SslFilter sslFilter = new SslFilter( sslContext );
...
5013:             // Configure the enabled cipher lists
5018:                 sslFilter.setEnabledCipherSuites( enabledCipherSuite );
...
5031:                 sslFilter.setEnabledProtocols( new String[]
5032:                     { "TLSv1", "TLSv1.1", "TLSv1.2", "TLSv1.3" } );
```

Cipher suites and enabled protocols are the *only* things ever configured on the filter. Additionally:

- A case-insensitive grep for `endpointidentificationalgorithm` across the **entire** api-all 2.1.7 sources tree returns **zero matches** — the string does not occur anywhere in the library, so no other code path sets it either. `HostnameVerifier`: also zero matches.
- There is no `SSLSocketFactory` path at all in 2.x (no `DefaultSslSocketFactory` class exists; `LdapNetworkConnection` is NIO/MINA-based and wraps an `SSLContext`, never a socket factory), so the "plain `sslSocketFactory.createSocket(host, port)` doesn't verify" generalisation doesn't even apply — the mechanism in play is `SSLEngine`.
- `LdapConnectionConfig.java:143-155` (`setDefaultTrustManager()`, run from the constructor): the default trust managers come from `TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())` with `init((KeyStore) null)` — i.e. the JDK's PKIX trust managers over `cacerts`.

### 2. MINA 2.2.9 supports endpoint identification, but only opt-in, default null

The effective MINA version is 2.2.9: the repo's `pom.xml` excludes api-all's transitive `mina-core` (api-all 2.1.7 declares 2.2.3) and re-declares `org.apache.mina:mina-core:2.2.9` (CVE-2024-52046). `mina-core-2.2.9-sources.jar` — `org/apache/mina/filter/ssl/SslFilter.java`:

```java
116:     private String identificationAlgorithm;          // no initializer → null
...
213:     public String getEndpointIdentificationAlgorithm() {
214:         return identificationAlgorithm;
...
223:     public void setEndpointIdentificationAlgorithm(String identificationAlgorithm) {
224:         this.identificationAlgorithm = identificationAlgorithm;
```

and the only place it would reach the engine, `protected SSLEngine createEngine(IoSession, InetSocketAddress)`:

```java
357:             sslEngine = sslContext.createSSLEngine(addr.getHostName(), addr.getPort());
...
380:         // Set the endpoint identification algorithm
381:         if (getEndpointIdentificationAlgorithm() != null) {
382:             SSLParameters sslParameters = sslEngine.getSSLParameters();
383:             sslParameters.setEndpointIdentificationAlgorithm(getEndpointIdentificationAlgorithm());
384:             sslEngine.setSSLParameters(sslParameters);
385:         }
```

So the hook exists in MINA, but (a) nothing in api-all calls it (layer 1), and (b) `createSSLEngine(host, port)` alone does **not** verify hostnames — per the JSSE contract the peer host/port are hints for session caching/Kerberos cipher suites, never identity checks. `addr` is `session.getRemoteAddress()` (`onConnected`, :314-315), which for the client side is the `InetSocketAddress` `LdapNetworkConnection` built from the configured host at `LdapNetworkConnection.java:713` — relevant for the fix below, not for the verdict.

### 3. SunJSSE checks identity only when the algorithm is set

Temurin 17.0.20.1 `src.zip` — `java.base/sun/security/ssl/X509TrustManagerImpl.java`, `checkTrusted(chain, authType, SSLEngine engine, checkClientTrusted)` (this is the class `TrustManagerFactory` with the default algorithm yields, i.e. exactly what `ServerConnectionPool.createTrustManager()` installs for `allowUntrustedSsl=false`):

```java
288:             // check endpoint identity
289:             String identityAlg = engine.getSSLParameters().
290:                     getEndpointIdentificationAlgorithm();
291:             if (identityAlg != null && !identityAlg.isEmpty()) {
292:                 checkIdentity(session, trustedChain,
293:                         identityAlg, checkClientTrusted);
```

Everything before :288 is `v.validate(...)` — chain building, validity, algorithm constraints — which still runs. The identity check at :291 is gated on a non-empty algorithm, and since neither MINA nor the API ever sets it, it is dead code on this stack. There is no JSSE system property that enables it globally either.

### 4. The connector's only TLS wiring

`src/main/java/com/evolveum/polygon/connector/ldap/connection/ServerConnectionPool.java`:

```java
396:         } else if (AbstractLdapConfiguration.CONNECTION_SECURITY_SSL.equals(connectionSecurity)) {
397:             connectionConfig.setUseSsl(true);
398:             connectionConfig.setTrustManagers(createTrustManager());
399:         } else if (AbstractLdapConfiguration.CONNECTION_SECURITY_STARTTLS.equals(connectionSecurity)) {
400:             connectionConfig.setUseTls(true);
401:             connectionConfig.setTrustManagers(createTrustManager());
```

```java
448:     private TrustManager[] createTrustManager() {
449:         if (configuration.isAllowUntrustedSsl()) {
450:             return new TrustManager[]{new NoVerificationTrustManager()}; // this is apache ldap default
451:         }
453:         String defaultAlgorithm = TrustManagerFactory.getDefaultAlgorithm();
455:             TrustManagerFactory tmf = TrustManagerFactory.getInstance(defaultAlgorithm);
456:             tmf.init((KeyStore) null); // load system default keystore (e.g. JDK cacerts)
457:             return tmf.getTrustManagers();
```

`NoVerificationTrustManager` (api-all sources) overrides every `checkServerTrusted` variant to do nothing but a debug log. The `runAs` special connections go through the same `createLdapConnectionConfig` (:619), so nothing differs there. Current default: `AbstractLdapConfiguration.java:99` — `private boolean allowUntrustedSsl = false;` (flipped to `true` in 2869853, restored in 9775a0a; at review snapshot time it was `true`).

## Connector-side behaviour (4 combinations of security × allowUntrustedSsl)

| connectionSecurity | allowUntrustedSsl | Certificate validation | Hostname verification |
|---|---|---|---|
| `ssl` | `true` | **none** — `NoVerificationTrustManager` accepts anything (self-signed, expired, untrusted, wrong host) | no |
| `ssl` | `false` | PKIX chain to a trust anchor in the JVM trust store (cacerts / `javax.net.ssl.trustStore`), validity dates, algorithm constraints | **no** — any trusted-CA certificate for any subject is accepted for the eDirectory host |
| `starttls` | `true` | none, as above (`startTls()` → same `addSslFilter()`, same trust managers) | no |
| `starttls` | `false` | PKIX as above | **no** |

(`none` = plaintext, outside the claim.)

So the attack surface differs by flag: `true` is open to *any* on-path attacker with *any* certificate; `false` is open to any on-path attacker holding a valid certificate chaining to any of the ~100+ public CAs in `cacerts` (or any anchor an admin has imported, including any certificate directly present in the store as its own anchor) — for *any* subject name. Bind DN, bind password and every password change travel over the resulting channel.

## Fix

The connector cannot reach the `SslFilter` (built inside the private `addSslFilter()`), and `LdapConnectionConfig` offers no endpoint-identification knob in 2.1.7 — `setTrustManagers(...)` is the only injection point, and it is the one the connector already uses. Minimal, self-contained fix in `ServerConnectionPool`:

1. Change `createTrustManager()` to take the `ServerDefinition` (it is already called per server, `:398`/`:401`).
2. In the `allowUntrustedSsl=false` branch, wrap each returned `X509TrustManager` in an `X509ExtendedTrustManager` that delegates everything, and additionally, in the `checkServerTrusted(chain, authType, SSLEngine engine)` and `checkServerTrusted(chain, authType, Socket socket)` overloads — i.e. *after* successful delegation — verifies the leaf certificate against the **configured** `serverDefinition.getHost()` (SAN `dNSName`/`iPAddress`, CN fallback per RFC 6125; `HttpsURLConnection.getDefaultHostnameVerifier().verify(host, engine.getHandshakeSession())` is a serviceable minimal implementation).

Verify against the configured host, not `engine.getPeerHost()`: the peer host comes from MINA's `session.getRemoteAddress()`, which here does carry the configured hostname (`LdapNetworkConnection.java:713`), but the configured value is authoritative and immune to resolution surprises. Leave the `allowUntrustedSsl=true` branch untouched — that is an explicit opt-in to insecurity, and layering hostname checks on `NoVerificationTrustManager` would be contradictory.

Upstream alternative (one line, belongs in Apache Directory, then in `Evolveum/connector-ldap` once released): in `addSslFilter()`, after `new SslFilter(sslContext)`:

```java
sslFilter.setEndpointIdentificationAlgorithm( "LDAPS" );
```

MINA 2.2.9 supports it (`SslFilter.java:223`) and SunJSSE accepts `"LDAP"`/`"LDAPS"` (`X509TrustManagerImpl.checkIdentity` → `HostnameChecker.TYPE_LDAP`), verifying against the peer host the engine was created with, i.e. the configured host. It fixes every consumer of the API, but changes default behaviour for all of them — the connector-local wrapper is the prudent near-term fix, the upstream line the right long-term one. A regression test against the docker rig: present the rig's certificate while configuring `host=localhost` vs `host=<container name>` and assert connect fails in exactly one of the two cases.

## What the prior review got right/wrong

**Right** — the substance of the claim, in every checkable detail: `addSslFilter()` configures only ciphers and protocols; `endpointIdentificationAlgorithm` appears nowhere in api-all 2.1.7; the PKIX path validates the chain but never the subject; this holds for both `ssl` and `starttls`; and the severity assessment is correct and, if anything, understated — the "obvious fix" to #6 (restoring `allowUntrustedSsl=false`, since done in 9775a0a) leaves every deployment still exposed to any trusted-CA certificate, which is precisely the attacker a hostname check exists to stop. Flagging it as unverified rather than publishing it as fact was the right call: it is exactly the kind of claim (library-internals + JSSE subtleties) that sounds authoritative and is usually quoted from a blog post. This time it wasn't.

**Wrong / worth sharpening (immaterial to the verdict)** — "any certificate from any trusted CA" elides that with `allowUntrustedSsl=false` the certificate must still be time-valid, algorithm-acceptable and chain to a trust anchor; it is the *subject* that is unconstrained, not the whole certificate. And the review's framing around `ServerConnectionPool.java:455` is fine but the causal locus is the library, not the connector: the connector installs exactly the trust managers a careful admin would expect, and the gap is that no component in the stack ever turns on identity checking. Also note for anyone re-reading `99-summary.md` today: #6's "defaults to `true` in this fork" was already fixed (`9775a0a`) before this verification — what survives of #6 is exactly the hostname gap this report confirms.
