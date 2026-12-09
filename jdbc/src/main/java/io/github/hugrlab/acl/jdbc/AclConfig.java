package io.github.hugrlab.acl.jdbc;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * One connection's settings: {@code jdbc:acl://host:port[?key=value&...]} plus the JDBC properties
 * (a property wins over the same key in the URL). The keys this driver owns are consumed here; every
 * other key is handed to Arrow's Flight SQL driver untouched ({@code useEncryption},
 * {@code disableCertificateVerification}, {@code tlsRootCerts}, {@code trustStore}, ...).
 */
final class AclConfig {
	static final String PREFIX = "jdbc:acl://";
	static final String DELEGATE_PREFIX = "jdbc:arrow-flight-sql://";

	/** How the driver obtains the token. {@code AUTO} picks one from what the connection supplies. */
	enum Flow {
		AUTO, AUTHCODE, DEVICE, PASSWORD, TOKEN
	}

	/**
	 * Which account a password sign-in is (spec 015, duckdb-acl spec 206): {@code AUTO} lets the node decide (its own
	 * user first, then an IdP's), {@code NATIVE} is a user of the node's own, {@code IDP} an identity provider's.
	 */
	enum Account {
		AUTO, NATIVE, IDP
	}

	/** Where acquired tokens are kept between connections. */
	enum Cache {
		MEMORY, FILE, NONE
	}

	/** What every statement of the connection is sent as (spec 006): data, management or native SQL. */
	enum Mode {
		DATA, MANAGE, NATIVE
	}

	/** How a STRUCT / MAP / LIST value is handed out by {@code getObject}. */
	enum Nested {
		OBJECT, JSON
	}

	// the keys this driver owns: documented in getPropertyInfo and never passed on
	static final String FLOW = "flow";
	static final String ISSUER = "issuer";
	static final String CLIENT_ID = "clientId";
	static final String CLIENT = "client";
	static final String SCOPE = "scope";
	static final String TOKEN = "token";
	static final String USER = "user";
	static final String PASSWORD = "password";
	static final String ACCOUNT = "account";
	static final String TOKEN_CACHE = "tokenCache";
	static final String TOKEN_CACHE_FILE = "tokenCacheFile";
	static final String LOGIN_TIMEOUT = "loginTimeout";
	static final String REDIRECT_PORT = "redirectPort";
	static final String DISCOVERY = "discovery";
	static final String LINEAGE_FROM_ENV = "lineageFromEnv";
	// spec 006: Arrow would send catalog as Flight SetSessionOptions, which the door refuses - ours, applied
	// with USE once the connection holds its session
	static final String CATALOG = "catalog";
	static final String SCHEMA = "schema";
	static final String MODE = "acl.mode";
	// duckdb-acl spec 120.3: the role an administrator's connection views the catalog as - declared on EVERY call
	// (the header below), so a session the door seats afresh is in the mode again; a refusal fails the connect
	static final String VIEW_AS = "acl.viewAs";
	static final String VIEW_AS_HEADER = "x-acl-view-as";
	// duckdb-acl spec 201: a native connection says so on every call - it sees the node's physical catalog as it is
	// (statements, the tree, USE), and the node refuses it to a principal without the passthrough scope
	static final String STATEMENT_MODE_HEADER = "x-acl-statement-mode";
	static final String NESTED = "nested";
	static final Set<String> OWN = Set.of(FLOW, ISSUER, CLIENT_ID, CLIENT, SCOPE, TOKEN, USER, PASSWORD, ACCOUNT, TOKEN_CACHE,
	    TOKEN_CACHE_FILE, LOGIN_TIMEOUT, REDIRECT_PORT, DISCOVERY, LINEAGE_FROM_ENV, CATALOG, SCHEMA, MODE, VIEW_AS, NESTED);

	// spec 004: the lineage parent an orchestrator hands its task (OpenLineage's own variables), sent
	// as the call headers the node reads (duckdb-acl spec 107/109) when the connection names none
	static final String PARENT_HEADER = "x-openlineage-parent";
	static final String ROOT_PARENT_HEADER = "x-openlineage-root-parent";
	static final String PARENT_ENV = "OPENLINEAGE_PARENT_ID";
	static final String ROOT_PARENT_ENV = "OPENLINEAGE_ROOT_PARENT_ID";
	// <namespace>/<job>/<runId>, the run id a UUID - the form the node accepts (duckdb-acl spec 109)
	private static final Pattern RUN_REF = Pattern.compile("[^/\\s]+(/[^\\s]*)?/[^/\\s]+/[0-9a-fA-F-]{36}");
	private static final Logger LOG = Logger.getLogger(AclConfig.class.getName());

	// read by the discovery handshake as well as passed on: the door is one TLS endpoint for both
	static final String USE_ENCRYPTION = "useEncryption";
	static final String DISABLE_CERT_VERIFICATION = "disableCertificateVerification";
	static final String TLS_ROOT_CERTS = "tlsRootCerts";

	final String host;
	final int port;
	final Flow flow;
	final String issuer;
	final String clientId;
	final String client;
	final String scope;
	final String token;
	final String user;
	final String password;
	final Account account;
	final Cache cache;
	final Path cacheFile;
	final int loginTimeoutSeconds;
	final int redirectPort;
	final boolean discovery;
	final boolean useEncryption;
	final boolean disableCertificateVerification;
	final String tlsRootCerts;
	final String catalog;
	final String schema;
	final Mode mode;
	final String viewAs;
	final Nested nested;
	private final Properties passthrough;

	private AclConfig(String host, int port, Properties all, UnaryOperator<String> env) throws SQLException {
		this.host = host;
		this.port = port;
		this.flow = parseEnum(Flow.class, all.getProperty(FLOW, "auto"), FLOW);
		this.issuer = blankToNull(all.getProperty(ISSUER));
		this.clientId = blankToNull(all.getProperty(CLIENT_ID));
		this.client = blankToNull(all.getProperty(CLIENT));
		this.scope = all.getProperty(SCOPE, "openid");
		this.token = blankToNull(all.getProperty(TOKEN));
		this.user = blankToNull(all.getProperty(USER));
		this.password = all.getProperty(PASSWORD);
		this.account = parseEnum(Account.class, all.getProperty(ACCOUNT, "auto"), ACCOUNT);
		this.cache = parseEnum(Cache.class, all.getProperty(TOKEN_CACHE, "memory"), TOKEN_CACHE);
		String file = blankToNull(all.getProperty(TOKEN_CACHE_FILE));
		this.cacheFile = file != null ? Path.of(file)
		                              : Path.of(System.getProperty("user.home"), ".acl-jdbc", "tokens.json");
		this.loginTimeoutSeconds = parseInt(all.getProperty(LOGIN_TIMEOUT, "300"), LOGIN_TIMEOUT);
		this.redirectPort = parseInt(all.getProperty(REDIRECT_PORT, "0"), REDIRECT_PORT);
		this.discovery = parseBool(all.getProperty(DISCOVERY, "true"));
		this.useEncryption = parseBool(all.getProperty(USE_ENCRYPTION, "true"));
		this.disableCertificateVerification = parseBool(all.getProperty(DISABLE_CERT_VERIFICATION, "false"));
		this.tlsRootCerts = blankToNull(all.getProperty(TLS_ROOT_CERTS));
		this.catalog = blankToNull(all.getProperty(CATALOG));
		this.schema = blankToNull(all.getProperty(SCHEMA));
		this.mode = parseEnum(Mode.class, all.getProperty(MODE, "data"), MODE);
		String declared = all.getProperty(VIEW_AS);
		if (declared != null && !declared.isEmpty() && declared.isBlank()) {
			throw new SQLException(VIEW_AS + " names no role");
		}
		this.viewAs = declared == null || declared.isEmpty() ? null : declared; // a role name as written, never trimmed
		if (viewAs != null && mode != Mode.DATA) {
			throw new SQLException(VIEW_AS + " views the catalog: it needs " + MODE + "=data, not " + mode);
		}
		if (viewAs != null && (blankToNull(all.getProperty(CATALOG)) != null || blankToNull(all.getProperty(SCHEMA)) != null)) {
			throw new SQLException(VIEW_AS + " views the role's catalog: a view-as session takes no " + CATALOG + " / "
			                       + SCHEMA + " (USE is refused in the mode)");
		}
		this.nested = parseEnum(Nested.class, all.getProperty(NESTED, "object"), NESTED);
		this.passthrough = new Properties();
		for (String key : all.stringPropertyNames()) {
			if (!OWN.contains(key)) {
				passthrough.setProperty(key, all.getProperty(key));
			}
		}
		passthrough.setProperty(USE_ENCRYPTION, Boolean.toString(useEncryption));
		if (viewAs != null) {
			// an unknown property is a call header to Arrow's driver: on every call, percent-encoded (headers are ASCII)
			passthrough.setProperty(VIEW_AS_HEADER, percentEncode(viewAs));
		}
		if (mode == Mode.NATIVE) {
			passthrough.setProperty(STATEMENT_MODE_HEADER, "native");
		}
		if (parseBool(all.getProperty(LINEAGE_FROM_ENV, "true"))) {
			fromEnv(PARENT_HEADER, PARENT_ENV, env);
			fromEnv(ROOT_PARENT_HEADER, ROOT_PARENT_ENV, env);
		}
	}

	/** Every byte outside RFC 3986's unreserved set as %XX - what the node's URLDecode reads back. */
	static String percentEncode(String text) {
		StringBuilder out = new StringBuilder();
		for (byte b : text.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
			char c = (char) (b & 0xff);
			if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_'
			    || c == '.' || c == '~') {
				out.append(c);
			} else {
				out.append('%').append(String.format("%02X", b & 0xff));
			}
		}
		return out.toString();
	}

	/**
	 * A header the connection does not set itself (in any case: gRPC lowercases header names), from the
	 * variable an orchestrator set. The environment is ambient - a value not in the node's form is
	 * skipped with a warning naming the variable, never the value, rather than failing every call.
	 */
	private void fromEnv(String header, String variable, UnaryOperator<String> env) {
		for (String key : passthrough.stringPropertyNames()) {
			if (key.equalsIgnoreCase(header)) {
				return; // the connection's own value wins
			}
		}
		String value = blankToNull(env.apply(variable));
		if (value == null) {
			return;
		}
		value = value.trim();
		if (!RUN_REF.matcher(value).matches()) {
			LOG.warning(variable + " is not <namespace>/<job>/<runId> with a UUID run id - not sent");
			return;
		}
		passthrough.setProperty(header, value);
	}

	static boolean accepts(String url) {
		return url != null && url.regionMatches(true, 0, PREFIX, 0, PREFIX.length());
	}

	static AclConfig parse(String url, Properties info) throws SQLException {
		return parse(url, info, System::getenv);
	}

	static AclConfig parse(String url, Properties info, UnaryOperator<String> env) throws SQLException {
		if (!accepts(url)) {
			throw new SQLException("not a duckdb-acl URL (expected " + PREFIX + "host:port): " + url);
		}
		String rest = url.substring(PREFIX.length());
		String query = "";
		int q = rest.indexOf('?');
		if (q >= 0) {
			query = rest.substring(q + 1);
			rest = rest.substring(0, q);
		}
		if (rest.endsWith("/")) {
			rest = rest.substring(0, rest.length() - 1);
		}
		String host = rest;
		int port = 443;
		int colon = rest.lastIndexOf(':');
		if (colon >= 0 && !rest.endsWith("]")) {
			host = rest.substring(0, colon);
			port = parseInt(rest.substring(colon + 1), "port");
		}
		if (host.isEmpty()) {
			throw new SQLException("no host in " + url);
		}
		Properties all = new Properties();
		for (String pair : query.split("&")) {
			if (pair.isEmpty()) {
				continue;
			}
			int eq = pair.indexOf('=');
			String key = decode(eq < 0 ? pair : pair.substring(0, eq));
			String value = eq < 0 ? "" : decode(pair.substring(eq + 1));
			all.setProperty(key, value);
		}
		if (info != null) {
			for (String key : info.stringPropertyNames()) {
				all.setProperty(key, info.getProperty(key));
			}
		}
		return new AclConfig(host, port, all, env);
	}

	/** The URL Arrow's driver connects with: the same door, its own scheme. */
	String delegateUrl() {
		return DELEGATE_PREFIX + host + ":" + port;
	}

	/** What Arrow's driver receives: every key this driver does not own, and the token. */
	Properties delegateProperties(String bearer) {
		Properties out = new Properties();
		out.putAll(passthrough);
		out.setProperty(TOKEN, bearer);
		return out;
	}

	/** The flow this connection runs, {@code AUTO} resolved. */
	Flow effectiveFlow(boolean browserAvailable) {
		if (flow != Flow.AUTO) {
			return flow;
		}
		if (token != null) {
			return Flow.TOKEN;
		}
		if (user != null && password != null && !password.isEmpty()) {
			return Flow.PASSWORD;
		}
		return browserAvailable ? Flow.AUTHCODE : Flow.DEVICE;
	}

	private static String decode(String s) {
		return URLDecoder.decode(s, StandardCharsets.UTF_8);
	}

	private static String blankToNull(String s) {
		return s == null || s.isBlank() ? null : s.trim();
	}

	private static int parseInt(String s, String key) throws SQLException {
		try {
			return Integer.parseInt(s.trim());
		} catch (NumberFormatException e) {
			throw new SQLException(key + " must be a number, not '" + s + "'");
		}
	}

	private static boolean parseBool(String s) {
		return s.equalsIgnoreCase("true") || s.equals("1") || s.equalsIgnoreCase("yes");
	}

	private static <E extends Enum<E>> E parseEnum(Class<E> type, String value, String key) throws SQLException {
		try {
			return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
		} catch (IllegalArgumentException e) {
			StringBuilder allowed = new StringBuilder();
			for (E option : type.getEnumConstants()) {
				allowed.append(allowed.length() > 0 ? ", " : "").append(option.name().toLowerCase(Locale.ROOT));
			}
			throw new SQLException(key + " must be one of " + allowed + ", not '" + value + "'");
		}
	}
}
