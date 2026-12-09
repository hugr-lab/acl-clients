package io.github.hugrlab.acl.jdbc;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns a connection's settings into a bearer. A password sign-in is the node's (spec 014): the user and password go
 * to the door, which signs in a native user, else runs an IdP's password grant as its own client. A browser or device
 * sign-in is the IdP's: which issuer (the door's discovery, or the connection's {@code issuer}/{@code clientId}), then
 * a cached access token, a silent refresh, or the flow itself - in that order. Acquisitions for the same sign-in run
 * one at a time, so the several connections a tool opens at once share one browser window (or one password check at
 * the node), not one each.
 */
final class TokenProvider {
	private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

	private final Discovery discovery;
	private final DoorSignIn door;
	private final Interaction interaction;

	TokenProvider(Discovery discovery, DoorSignIn door, Interaction interaction) {
		this.discovery = discovery;
		this.door = door;
		this.interaction = interaction;
	}

	String acquire(AclConfig config) throws AuthException {
		AclConfig.Flow flow = config.effectiveFlow(interaction.browserAvailable());
		if (flow == AclConfig.Flow.TOKEN) {
			if (config.token == null) {
				throw new AuthException("flow=token needs the token property");
			}
			return config.token;
		}
		if (flow == AclConfig.Flow.PASSWORD) {
			return passwordAtTheDoor(config);
		}
		String flowName = flowName(flow);
		DoorIssuer chosen = chooseIssuer(config, flowName);
		String clientId = config.clientId != null ? config.clientId : chooseClient(config, chosen, flowName);
		Oidc oidc = endpoints(chosen);
		String key = TokenCache.key(chosen.issuer(), clientId, "interactive");
		TokenCache cache = TokenCache.of(config);
		synchronized (LOCKS.computeIfAbsent(key, k -> new Object())) {
			long now = Flows.now();
			Tokens cached = cache.get(key);
			if (cached != null && cached.accessUsable(now)) {
				return cached.accessToken();
			}
			if (cached != null && cached.refreshUsable(now)) {
				try {
					Tokens refreshed = Flows.refresh(oidc, clientId, cached);
					cache.put(key, refreshed);
					return refreshed.accessToken();
				} catch (AuthException e) {
					cache.remove(key); // a refused refresh (session ended at the IdP): sign in again
				}
			}
			Tokens fresh = flow == AclConfig.Flow.DEVICE
			                   ? Flows.device(oidc, clientId, config.scope, interaction, config.loginTimeoutSeconds)
			                   : Flows.authorizationCode(oidc, clientId, config.scope, interaction, config.redirectPort,
			                       config.loginTimeoutSeconds);
			cache.put(key, fresh);
			return fresh.accessToken();
		}
	}

	/**
	 * The node's password sign-in. No issuer is chosen here: the node picks - a native user first, then each IdP client
	 * the door lets run the password grant (duckdb-acl specs 064, 192). The bearer it answers is kept until its own
	 * {@code exp}, keyed by the door and the password too - a wrong password never gets the right one's bearer - and in
	 * memory only: not even a hash of a password goes to disk.
	 */
	private String passwordAtTheDoor(AclConfig config) throws AuthException {
		if (config.user == null || config.password == null) {
			throw new AuthException("flow=password needs user and password");
		}
		// the TLS the bearer was earned over is part of its key: one a door answered while its certificate went unchecked
		// is never handed to a connection that checks it
		// ... and the account it names: a native user's ticket is never handed to the same name's IdP sign-in
		String account = config.account == AclConfig.Account.IDP
		                     ? "idp:" + (config.issuer == null ? "" : config.issuer) + ":"
		                           + (config.client == null ? "" : config.client)
		                     : config.account.name().toLowerCase(java.util.Locale.ROOT);
		String key = TokenCache.key(config.host + ":" + config.port + "|" + tlsMode(config), "door|" + account,
		    "user:" + config.user + ":" + sha256(config.password));
		TokenCache cache = config.cache == AclConfig.Cache.NONE ? new TokenCache.None() : new TokenCache.Memory();
		synchronized (LOCKS.computeIfAbsent(key, k -> new Object())) {
			long now = Flows.now();
			Tokens cached = cache.get(key);
			if (cached != null && cached.accessUsable(now)) {
				return cached.accessToken();
			}
			String bearer;
			try {
				bearer = door.signIn(config);
			} catch (AuthException e) {
				throw e;
			} catch (IOException e) {
				throw new AuthException(e.getMessage(), e);
			}
			cache.put(key, Tokens.ofBearer(bearer));
			return bearer;
		}
	}

	/** The flow as the door names it in a client's {@code flows}: the IdP's sign-ins the driver runs itself. */
	private static String flowName(AclConfig.Flow flow) {
		return flow == AclConfig.Flow.DEVICE ? "device" : "authcode";
	}

	/**
	 * The connection's issuer when it names one (by URL or by the door's name), else the first issuer
	 * the door trusts that has a client for this flow, else the first with any client.
	 */
	private DoorIssuer chooseIssuer(AclConfig config, String flow) throws AuthException {
		List<DoorIssuer> issuers = List.of();
		if (config.discovery) {
			try {
				issuers = discovery.discover(config);
			} catch (UntrustedDoorException e) {
				// not a discovery problem: no issuer or client set here would get past it
				throw new AuthException(e.getMessage(), e);
			} catch (IOException e) {
				if (config.issuer == null) {
					throw new AuthException("could not ask the door which issuer to sign in with (" + e.getMessage()
					                            + ") - set the issuer and clientId properties",
					    e);
				}
			}
		}
		if (config.issuer != null) {
			for (DoorIssuer issuer : issuers) {
				if (sameIssuer(issuer.issuer(), config.issuer) || config.issuer.equals(issuer.name())) {
					return issuer;
				}
			}
			if (!issuers.isEmpty()) {
				throw new AuthException("the door does not trust the issuer " + config.issuer + "; it trusts "
				                        + issuers.stream().map(DoorIssuer::issuer).toList());
			}
			return DoorIssuer.configured(config.issuer);
		}
		if (config.clientId != null && !issuers.isEmpty()) {
			return issuers.get(0); // the connection's own client: any issuer the door names will do
		}
		for (DoorIssuer issuer : issuers) {
			if (issuer.clients().stream().anyMatch(c -> c.runs(flow))) {
				return issuer;
			}
		}
		for (DoorIssuer issuer : issuers) {
			if (!issuer.clients().isEmpty()) {
				return issuer;
			}
		}
		if (!issuers.isEmpty()) {
			return issuers.get(0);
		}
		throw new AuthException("the door names no issuer to sign in with - set the issuer and clientId properties, "
		                        + "or connect with a token");
	}

	/** The connection's client by name, else the issuer's first client that runs the flow, else its first. */
	private static String chooseClient(AclConfig config, DoorIssuer issuer, String flow) throws AuthException {
		if (config.client != null) {
			for (DoorIssuer.DoorClient client : issuer.clients()) {
				if (config.client.equals(client.name())) {
					return client.clientId();
				}
			}
			throw new AuthException("the door names no client " + config.client + " for " + issuer.issuer()
			                        + "; it names " + issuer.clients().stream().map(DoorIssuer.DoorClient::name).toList());
		}
		for (DoorIssuer.DoorClient client : issuer.clients()) {
			if (client.runs(flow)) {
				return client.clientId();
			}
		}
		if (!issuer.clients().isEmpty()) {
			return issuer.clients().get(0).clientId();
		}
		throw new AuthException("the door names no client for " + issuer.issuer()
		                        + " - set the clientId property (a public OIDC client of that issuer)");
	}

	private static Oidc endpoints(DoorIssuer issuer) throws AuthException {
		try {
			return Oidc.discover(issuer.issuer());
		} catch (IOException e) {
			if (issuer.tokenEndpoint() != null) {
				// the door's own copy of the endpoints: enough for password and device, not the browser
				return new Oidc(issuer.issuer(), issuer.authorizationEndpoint(), issuer.tokenEndpoint(),
				    issuer.deviceEndpoint());
			}
			throw new AuthException("could not read the endpoints of " + issuer.issuer() + ": " + e.getMessage(), e);
		}
	}

	private static String tlsMode(AclConfig config) {
		if (!config.useEncryption) {
			return "plain";
		}
		if (config.disableCertificateVerification) {
			return "unchecked";
		}
		return config.tlsRootCerts == null ? "checked" : "checked:" + config.tlsRootCerts;
	}

	private static String sha256(String text) {
		try {
			byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
			                    .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
			return java.util.HexFormat.of().formatHex(digest);
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	private static boolean sameIssuer(String a, String b) {
		return strip(a).equals(strip(b));
	}

	private static String strip(String s) {
		return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
	}
}
