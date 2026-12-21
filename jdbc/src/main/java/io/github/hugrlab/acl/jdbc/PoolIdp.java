package io.github.hugrlab.acl.jdbc;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The identity provider a service signs in at: the one the pool names, or the only one the door offers. Its certificate
 * is checked against the system's roots and the door's CA file (a cluster's own CA signs both), and a form that carries
 * a credential follows no redirect.
 */
final class PoolIdp {
	private final Discovery discovery;
	private final AclConfig config;
	private final HttpClient client;
	private String tokenEndpoint;

	PoolIdp(Discovery discovery, AclConfig config) throws AuthException {
		this.discovery = discovery;
		this.config = config;
		HttpClient.Builder builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
		                                 .followRedirects(HttpClient.Redirect.NEVER);
		if (config.tlsRootCerts != null) {
			builder.sslContext(trusting(config.tlsRootCerts));
		}
		this.client = builder.build();
	}

	/** Where the grants go; asked of the door once, an error not kept. */
	synchronized String tokenEndpoint() throws java.sql.SQLException {
		if (tokenEndpoint == null) {
			DoorIssuer issuer = choose();
			tokenEndpoint = issuer.tokenEndpoint() != null ? issuer.tokenEndpoint() : readTokenEndpoint(issuer.issuer());
		}
		return tokenEndpoint;
	}

	private DoorIssuer choose() throws java.sql.SQLException {
		boolean byUrl = config.issuer != null && config.issuer.contains("://");
		List<DoorIssuer> offered = List.of();
		try {
			offered = discovery.discover(config);
		} catch (UntrustedDoorException e) {
			throw new AuthException(e.getMessage(), e);
		} catch (IOException e) {
			if (!byUrl) {
				throw new AuthException("could not ask the door for its identity providers: " + e.getMessage(), e);
			}
		}
		if (config.issuer != null) {
			for (DoorIssuer issuer : offered) {
				if (config.issuer.equalsIgnoreCase(issuer.name()) || bare(issuer.issuer()).equals(bare(config.issuer))) {
					return issuer;
				}
			}
			if (byUrl && offered.isEmpty()) {
				return DoorIssuer.configured(config.issuer);
			}
			throw new AuthException("the node does not trust the issuer " + config.issuer + "; it trusts " + names(offered));
		}
		// an issuer the door offers no way to sign in at (a cluster's: its workloads bring their tokens) is no choice
		List<DoorIssuer> candidates = offered.stream()
		                                  .filter(i -> i.tokenEndpoint() != null || !i.clients().isEmpty()).toList();
		if (candidates.size() != 1) {
			throw new PoolException(PoolError.IDP_NOT_CHOSEN,
			    candidates.isEmpty() ? "the node offers no identity provider to sign in with"
			                         : "the node offers several identity providers, name one: " + names(candidates),
			    null);
		}
		return candidates.get(0);
	}

	private static String names(List<DoorIssuer> issuers) {
		StringJoiner out = new StringJoiner(", ").setEmptyValue("none");
		issuers.forEach(i -> out.add(i.name() == null ? i.issuer() : i.name() + " (" + i.issuer() + ")"));
		return out.toString();
	}

	private static String bare(String url) {
		return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
	}

	private String readTokenEndpoint(String issuer) throws AuthException {
		Http.Response document = send(HttpRequest.newBuilder(
		    URI.create(bare(issuer) + "/.well-known/openid-configuration")).GET(), "the endpoints of " + issuer);
		String endpoint = document.text("token_endpoint");
		if (!document.ok() || endpoint == null) {
			throw new AuthException("the issuer " + issuer + " answered no token endpoint (HTTP " + document.status() + ")");
		}
		return endpoint;
	}

	/** One grant; {@code refused} is what a refusal means, null for a sign-in's. */
	Tokens grant(Map<String, String> form, String what, PoolError refused) throws java.sql.SQLException {
		StringJoiner body = new StringJoiner("&");
		form.forEach((k, v) -> {
			if (v != null && !v.isEmpty()) {
				body.add(Http.encode(k) + "=" + Http.encode(v));
			}
		});
		Http.Response answer = send(HttpRequest.newBuilder(URI.create(tokenEndpoint()))
		                                .header("Content-Type", "application/x-www-form-urlencoded")
		                                .POST(HttpRequest.BodyPublishers.ofString(body.toString())), what);
		if (!answer.ok()) {
			String text = answer.text("error"); // the code: a description may quote what was sent
			String message = "the identity provider refused " + what + ": " + (text == null ? "HTTP " + answer.status() : text);
			// a server's failure is no refusal
			throw refused == null || answer.status() >= 500 ? new AuthException(message)
			                                                : new PoolException(refused, message, null);
		}
		Tokens tokens = Tokens.from(answer, Flows.now());
		if (tokens.accessToken() == null) {
			throw new AuthException("the identity provider answered " + what + " without an access token");
		}
		return tokens.expiresAt() > 0 ? tokens : Tokens.ofBearer(tokens.accessToken());
	}

	private Http.Response send(HttpRequest.Builder request, String what) throws AuthException {
		try {
			HttpResponse<byte[]> answer = client.send(request.timeout(Duration.ofSeconds(15))
			                                              .header("Accept", "application/json").build(),
			    HttpResponse.BodyHandlers.ofByteArray());
			Map<String, Object> body;
			try {
				body = Http.parse(answer.body());
			} catch (IOException e) {
				body = Map.of();
			}
			return new Http.Response(answer.statusCode(), body);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AuthException(what + ": interrupted", e);
		} catch (IOException e) {
			throw new AuthException(what + ": the identity provider did not answer (" + e + ")", e);
		}
	}

	/** The system's roots and those of a PEM file. */
	private static SSLContext trusting(String pem) throws AuthException {
		try (InputStream in = new FileInputStream(pem)) {
			KeyStore own = KeyStore.getInstance(KeyStore.getDefaultType());
			own.load(null, null);
			int n = 0;
			for (var certificate : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
				own.setCertificateEntry("ca-" + n++, certificate);
			}
			List<X509TrustManager> managers = new ArrayList<>();
			for (KeyStore store : new KeyStore[] {null, own}) {
				TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
				factory.init(store);
				for (TrustManager manager : factory.getTrustManagers()) {
					if (manager instanceof X509TrustManager x509) {
						managers.add(x509);
					}
				}
			}
			SSLContext context = SSLContext.getInstance("TLS");
			context.init(null, new TrustManager[] {new Either(managers)}, null);
			return context;
		} catch (IOException | GeneralSecurityException e) {
			throw new AuthException("could not read the CA file " + pem + ": " + e.getMessage(), e);
		}
	}

	/** A certificate one of them trusts. The client's own endpoint identification still checks the name. */
	private record Either(List<X509TrustManager> managers) implements X509TrustManager {
		@Override
		public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
			throw new CertificateException("no server");
		}

		@Override
		public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
			CertificateException refused = new CertificateException("no roots");
			for (X509TrustManager manager : managers) {
				try {
					manager.checkServerTrusted(chain, type);
					return;
				} catch (CertificateException e) {
					refused = e;
				}
			}
			throw refused;
		}

		@Override
		public X509Certificate[] getAcceptedIssuers() {
			return managers.stream().flatMap(m -> java.util.Arrays.stream(m.getAcceptedIssuers()))
			    .toArray(X509Certificate[]::new);
		}
	}
}
