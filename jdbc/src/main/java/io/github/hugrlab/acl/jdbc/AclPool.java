package io.github.hugrlab.acl.jdbc;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.apache.arrow.driver.jdbc.ArrowFlightConnection;
import org.apache.arrow.driver.jdbc.ArrowFlightJdbcDriver;

/**
 * A service's connection pool, whose connections run statements as the service's users (acl-clients spec 018): N durable
 * sessions of the service's own principal, each leased to one caller at a time, who may {@linkplain ActAs act as} a user.
 * The user's rights decide every statement then - the pool is only the channel.
 *
 * <pre>{@code
 * AclPool pool = AclPool.builder("jdbc:acl://sql.example.com:443")
 *     .workload(Credential.file(Path.of("/var/run/secrets/hugr/token")))
 *     .maxSize(16)
 *     .build();
 * try (Connection c = pool.getConnection(ActAs.token(userToken)); ...) { ... }
 * }</pre>
 *
 * As a {@link DataSource} it hands out the pool's own principal's connections; {@link #actingFor} is a view for one user.
 * What an error means is {@link PoolError#of}. Thread-safe.
 */
public final class AclPool implements DataSource, AutoCloseable {
	private static final Logger LOG = Logger.getLogger(AclPool.class.getName());

	/** What a pool has and has done. */
	public record Stats(int total, int idle, int leased, int max, long acquires, long actingAcquires, long waitedAcquires,
	                    Duration waited, long affinityHits, long opened, long replaced, long exchanges) {
	}

	static final class Session {
		final AclConnection connection;
		final PoolBinding binding;
		final long created = System.nanoTime();
		long used = created;
		long heard = created; // when the node last answered it
		PoolTokens.User user; // whom it served last

		Session(AclConnection connection, PoolBinding binding) {
			this.connection = connection;
			this.binding = binding;
		}

		boolean answers(long timeoutMs) {
			try {
				binding.touch(timeoutMs);
				heard = System.nanoTime();
				return true;
			} catch (RuntimeException e) {
				return false;
			}
		}
	}

	private final AclConfig config;
	private final Driver arrow;
	private final PoolTokens.Source principal;
	private final PoolTokens.Exchanger exchanger;
	private final int min;
	private final int max;
	private final boolean affinity;
	private final long timeout;
	private final long period;
	private final long lifetime;
	private final long idleTime;

	private final ReentrantLock lock = new ReentrantLock(true);
	private final Condition freed = lock.newCondition();
	private final Deque<Session> idle = new ArrayDeque<>(); // the least recently used first
	private int busy; // leased, being opened or checked
	private boolean closed;
	private long suspect = System.nanoTime(); // when one was last lost: an idle one not heard of since is asked first
	private long acquires;
	private long actingAcquires;
	private long waitedAcquires;
	private long waitedNanos;
	private long affinityHits;
	private long opened;
	private long replaced;
	private final Thread keeper;

	/** @param url {@code jdbc:acl://host:port} with the connection's settings; the principal is the builder's to name */
	public static Builder builder(String url) {
		return new Builder(url);
	}

	/** A pool's settings. */
	public static final class Builder {
		private final String url;
		private final Properties properties = new Properties();
		private Discovery discovery = new FlightDiscovery();
		private DoorSignIn door = new FlightDoorSignIn();
		private String flow; // workload, client, native
		private String name;
		private Credential proof;
		private boolean assertion;
		private String scope;
		private String audience;
		private String exchangeScope;
		private String exchangeClient;
		private Credential exchangeProof;
		private boolean exchangeAssertion;
		private int minSize;
		private int maxSize = 4;
		private boolean affinity = true;
		private Duration timeout = Duration.ofSeconds(30);
		private Duration healthCheckPeriod = Duration.ofMinutes(5);
		private Duration maxLifetime = Duration.ofHours(1);
		private Duration maxIdle = Duration.ofMinutes(30);

		private Builder(String url) {
			this.url = Objects.requireNonNull(url, "url");
		}

		Builder signIns(Discovery discovery, DoorSignIn door) {
			this.discovery = discovery;
			this.door = door;
			return this;
		}

		private Builder principal(String flow, String name, Credential proof, boolean assertion) {
			if (this.flow != null) {
				throw new IllegalStateException("the pool has a principal already");
			}
			this.flow = flow;
			this.name = name;
			this.proof = Objects.requireNonNull(proof, "credential");
			this.assertion = assertion;
			return this;
		}

		/** The pool is a workload that brings its own token: the node trusts its issuer. No secret at all. */
		public Builder workload(Credential token) {
			return principal("workload", null, token, false);
		}

		/** The pool is a service account of the identity provider, proven by its secret. */
		public Builder clientCredentials(String clientId, Credential secret) {
			return principal("client", Objects.requireNonNull(clientId, "clientId"), secret, false);
		}

		/** The pool is a service account of the identity provider, proven by the workload's token: no secret. */
		public Builder clientAssertion(String clientId, Credential token) {
			return principal("client", Objects.requireNonNull(clientId, "clientId"), token, true);
		}

		/** The pool is a user of the node's own. */
		public Builder nativeUser(String user, Credential password) {
			return principal("native", Objects.requireNonNull(user, "user"), password, false);
		}

		/** The scope a service account asks for. */
		public Builder scope(String scope) {
			this.scope = scope;
			return this;
		}

		/** The identity provider, by the node's name for it or its URL; needed when the node offers several. */
		public Builder issuer(String issuer) {
			properties.setProperty(AclConfig.ISSUER, issuer);
			return this;
		}

		/**
		 * Users' tokens are not the platform's: each is exchanged at the identity provider (RFC 8693) for the user's token
		 * for {@code audience}, by the pool's own service account unless {@link #exchangeAs} names another.
		 */
		public Builder exchange(String audience) {
			this.audience = Objects.requireNonNull(audience, "audience");
			return this;
		}

		/** The scope of an exchange. */
		public Builder exchangeScope(String scope) {
			this.exchangeScope = scope;
			return this;
		}

		/** The client that exchanges, proven by its secret. */
		public Builder exchangeAs(String clientId, Credential secret) {
			this.exchangeClient = Objects.requireNonNull(clientId, "clientId");
			this.exchangeProof = Objects.requireNonNull(secret, "secret");
			this.exchangeAssertion = false;
			return this;
		}

		/** The client that exchanges, proven by the workload's token. */
		public Builder exchangeAsAssertion(String clientId, Credential token) {
			exchangeAs(clientId, token);
			this.exchangeAssertion = true;
			return this;
		}

		/** A connection's setting, as in the URL ({@code tlsRootCerts}, {@code nested}). */
		public Builder property(String key, String value) {
			properties.setProperty(key, value);
			return this;
		}

		/** The sessions kept open; 0. */
		public Builder minSize(int sessions) {
			this.minSize = sessions;
			return this;
		}

		/** The sessions at most; 4. */
		public Builder maxSize(int sessions) {
			this.maxSize = sessions;
			return this;
		}

		/** Whether a user is given the session that served the user last, when it is idle; true. */
		public Builder affinity(boolean affinity) {
			this.affinity = affinity;
			return this;
		}

		/** How long a lease is waited for; 30 seconds. */
		public Builder connectionTimeout(Duration timeout) {
			this.timeout = timeout;
			return this;
		}

		/** How often an idle session is asked whether it is there; 5 minutes, below the node's idle timeout. */
		public Builder healthCheckPeriod(Duration period) {
			this.healthCheckPeriod = period;
			return this;
		}

		/** How long a session lives; an hour. */
		public Builder maxLifetime(Duration lifetime) {
			this.maxLifetime = lifetime;
			return this;
		}

		/** How long a session above {@link #minSize} stays idle; 30 minutes. */
		public Builder maxIdle(Duration idle) {
			this.maxIdle = idle;
			return this;
		}

		/** Signs the pool in and opens its first session: what is wrong with the settings is thrown here. */
		public AclPool build() throws SQLException {
			if (flow == null) {
				throw new IllegalStateException("whom does the pool sign in as? workload, clientCredentials, "
				                                + "clientAssertion or nativeUser");
			}
			if (minSize < 0 || maxSize < 1 || minSize > maxSize) {
				throw new IllegalArgumentException("minSize " + minSize + ", maxSize " + maxSize);
			}
			for (Duration each : new Duration[] {healthCheckPeriod, maxLifetime, maxIdle}) {
				if (each.toMillis() <= 0) {
					throw new IllegalArgumentException("a period of the pool must be positive, not " + each);
				}
			}
			return new AclPool(this);
		}
	}

	private AclPool(Builder b) throws SQLException {
		config = AclConfig.parse(b.url, b.properties);
		if (config.flow != AclConfig.Flow.AUTO || config.token != null || config.user != null || config.password != null) {
			throw new SQLException("duckdb-acl: a pool's principal is named by its builder, not by the URL's flow, token, "
			                       + "user or password");
		}
		if (config.viewAs != null) {
			throw new SQLException("duckdb-acl: " + AclConfig.VIEW_AS + " is not a pool's");
		}
		arrow = new ArrowFlightJdbcDriver();
		min = b.minSize;
		max = b.maxSize;
		affinity = b.affinity;
		timeout = b.timeout.toNanos();
		period = b.healthCheckPeriod.toNanos();
		lifetime = b.maxLifetime.toNanos();
		idleTime = b.maxIdle.toNanos();
		PoolIdp idp = new PoolIdp(b.discovery, config);
		principal = principal(b, idp);
		exchanger = b.audience == null ? null : exchanger(b, idp);
		if (exchanger != null) {
			idp.tokenEndpoint();
		}
		idle.add(open());
		keeper = new Thread(this::keep, "acl-pool");
		keeper.setDaemon(true);
		keeper.start();
	}

	private PoolTokens.Source principal(Builder b, PoolIdp idp) {
		return switch (b.flow) {
			case "workload" -> new PoolTokens.Renewing(30, () -> {
				Tokens token = Tokens.ofBearer(b.proof.read());
				if (token.expiresAt() > 0 && token.expiresAt() <= Flows.now()) {
					throw new AuthException("the workload's token in " + b.proof + " has expired");
				}
				return token;
			});
			case "client" -> new PoolTokens.Renewing(0, () -> {
				Map<String, String> form = new LinkedHashMap<>();
				form.put("grant_type", "client_credentials");
				form.put("client_id", b.name);
				form.put("scope", b.scope);
				prove(form, b.proof, b.assertion);
				return idp.grant(form, "the client credentials", null);
			});
			default -> new PoolTokens.Renewing(0, () -> {
				Properties user = new Properties();
				user.putAll(b.properties);
				user.setProperty(AclConfig.USER, b.name);
				user.setProperty(AclConfig.PASSWORD, b.proof.read());
				user.setProperty(AclConfig.ACCOUNT, "native");
				try {
					return Tokens.ofBearer(b.door.signIn(AclConfig.parse(b.url, user)));
				} catch (java.io.IOException e) {
					throw new AuthException(e.getMessage(), e);
				}
			});
		};
	}

	private static PoolTokens.Exchanger exchanger(Builder b, PoolIdp idp) {
		String client = b.exchangeClient != null ? b.exchangeClient : b.name;
		Credential proof = b.exchangeProof != null ? b.exchangeProof : b.proof;
		boolean assertion = b.exchangeProof != null ? b.exchangeAssertion : b.assertion;
		if (b.exchangeProof == null && !b.flow.equals("client")) {
			throw new IllegalStateException("a token exchange needs a client of the identity provider: exchangeAs(...)");
		}
		Map<String, String> fixed = new LinkedHashMap<>();
		fixed.put("client_id", client);
		fixed.put("audience", b.audience);
		fixed.put("scope", b.exchangeScope);
		fixed.put("subject_token_type", "urn:ietf:params:oauth:token-type:access_token");
		fixed.put("requested_token_type", "urn:ietf:params:oauth:token-type:access_token");
		return new PoolTokens.Exchanger(idp, fixed, form -> prove(form, proof, assertion));
	}

	private static void prove(Map<String, String> form, Credential proof, boolean assertion) throws AuthException {
		if (assertion) {
			form.put("client_assertion_type", "urn:ietf:params:oauth:client-assertion-type:jwt-bearer");
			form.put("client_assertion", proof.read());
		} else {
			form.put("client_secret", proof.read());
		}
	}

	private Session open() throws SQLException {
		Connection connection;
		try {
			connection = arrow.connect(config.delegateUrl(), config.delegateProperties(principal.get()));
		} catch (SQLException | RuntimeException e) {
			if (UntrustedDoorException.isCertificateFailure(e)) {
				throw new AuthException(new UntrustedDoorException(config.host, config.port, e).getMessage(), e);
			}
			throw e;
		}
		try {
			PoolBinding binding = PoolBinding.install(connection, principal);
			try {
				binding.touch(TimeUnit.SECONDS.toMillis(60)); // the session's cookie, before a statement needs it
			} catch (RuntimeException e) {
				throw new SQLException("duckdb-acl: the node did not open a session: " + e.getMessage(), "08001", e);
			}
			AclConnection opening = new AclConnection(connection, config);
			Session session = new Session(opening, binding);
			lock.lock();
			try {
				opened++;
			} finally {
				lock.unlock();
			}
			return session;
		} catch (SQLException | RuntimeException e) {
			end(connection, true);
			throw e;
		}
	}

	/** A connection of the pool's own principal. */
	@Override
	public Connection getConnection() throws SQLException {
		return lease(null);
	}

	/** A connection that acts for a user until it is closed. */
	public Connection getConnection(ActAs user) throws SQLException {
		return lease(Objects.requireNonNull(user, "user"));
	}

	/** A view of the pool whose connections act for one user: for a framework that takes a {@link DataSource}. */
	public DataSource actingFor(ActAs user) {
		return new Acting(Objects.requireNonNull(user, "user"));
	}

	private Connection lease(ActAs user) throws SQLException {
		PoolTokens.Source token = null;
		PoolTokens.User key = null;
		if (user != null) {
			// before a session is taken: an exchange is the identity provider's time, not the session's
			token = () -> exchanger == null ? user.current() : exchanger.exchange(user.current());
			key = PoolTokens.User.of(token.get());
		}
		long started = System.nanoTime();
		boolean waited = false;
		lock.lock();
		try {
			long left = timeout;
			while (!closed && busy >= max) {
				waited = true;
				if (left <= 0) {
					throw new PoolException(PoolError.TIMEOUT, "every connection is leased (maxSize " + max + "), waited "
					                                               + TimeUnit.NANOSECONDS.toMillis(timeout) + " ms", null);
				}
				left = freed.awaitNanos(left);
			}
			busy++;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new PoolException(PoolError.TIMEOUT, "interrupted while waiting for a connection", e);
		} finally {
			lock.unlock();
		}
		Session session;
		boolean hit;
		try {
			session = take(key);
			hit = key != null && key.equals(session.user);
		} catch (SQLException | RuntimeException | Error e) {
			free();
			throw e;
		}
		session.user = key;
		session.binding.begin(token);
		lock.lock();
		try {
			acquires++;
			if (user != null) {
				actingAcquires++;
				affinityHits += hit ? 1 : 0;
			}
			if (waited) {
				waitedAcquires++;
				waitedNanos += System.nanoTime() - started;
			}
		} finally {
			lock.unlock();
		}
		return PoolLease.of(this, session, user != null);
	}

	private void free() {
		lock.lock();
		try {
			busy--;
			freed.signal();
		} finally {
			lock.unlock();
		}
	}

	/** An idle session, or a new one; the caller is counted busy. */
	private Session take(PoolTokens.User key) throws SQLException {
		while (true) {
			Session session = null;
			boolean asked;
			lock.lock();
			try {
				if (closed) {
					throw new PoolException(PoolError.CLOSED, "the pool is closed", null);
				}
				if (affinity && key != null) {
					for (Iterator<Session> it = idle.descendingIterator(); it.hasNext() && session == null;) {
						Session each = it.next();
						if (key.equals(each.user)) {
							session = each;
							it.remove();
						}
					}
				}
				if (session == null) {
					session = idle.pollFirst(); // the least recently used: the others may still be some other user's
				}
				asked = session != null && session.heard - suspect <= 0;
			} finally {
				lock.unlock();
			}
			if (session == null) {
				return open();
			}
			if (!asked || session.answers(TimeUnit.SECONDS.toMillis(10))) {
				return session;
			}
			if (Thread.currentThread().isInterrupted()) { // the caller's, and no news of the session
				lock.lock();
				try {
					idle.addFirst(session);
				} finally {
					lock.unlock();
				}
				throw new PoolException(PoolError.TIMEOUT, "interrupted while a session was asked", null);
			}
			discard(session, true);
		}
	}

	/** A lease's session, back or given up. */
	void give(Session session, boolean changed) {
		if (!changed) { // under the user's token: a prepared statement is the user's to close
			PoolBinding.closing(TimeUnit.SECONDS.toMillis(5), () -> {
				try {
					FlightSessionEnd.closeStatements(session.connection.unwrap(ArrowFlightConnection.class));
				} catch (SQLException e) {
					throw new IllegalStateException(e); // Arrow's connection is always under ours
				}
			});
		}
		session.binding.end();
		boolean healthy = !changed && !session.binding.uncertain();
		boolean lost = session.binding.lost();
		long now = System.nanoTime();
		boolean kept;
		lock.lock();
		try {
			kept = healthy && !lost && !closed && now - session.created < lifetime;
			if (kept) {
				session.used = session.heard = now;
				idle.addLast(session);
			}
		} finally {
			lock.unlock();
		}
		if (!kept) {
			discard(session, lost);
		}
		free();
	}

	private void discard(Session session, boolean lost) {
		if (lost) {
			lock.lock();
			try {
				replaced++;
				suspect = System.nanoTime();
			} finally {
				lock.unlock();
			}
		}
		end(session.connection, lost);
	}

	/** Ends a session on the node; one that is gone is not waited for. */
	private static void end(Connection connection, boolean gone) {
		Thread ending = new Thread(() -> {
			PoolBinding.own(TimeUnit.SECONDS.toMillis(10), () -> {
				try {
					connection.close();
				} catch (SQLException | RuntimeException e) {
					LOG.log(Level.FINE, "a pooled session's close", e);
				}
			});
		}, "acl-pool-close");
		ending.setDaemon(true);
		ending.start();
		if (!gone) {
			try {
				ending.join(TimeUnit.SECONDS.toMillis(5));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}
	}

	private void keep() {
		long wait = Math.max(1, TimeUnit.NANOSECONDS.toMillis(Math.min(period, Math.min(lifetime, idleTime)) / 2));
		while (true) {
			check();
			try {
				Thread.sleep(wait);
			} catch (InterruptedException e) {
				return; // the pool's close
			}
		}
	}

	/** Closes what is old or too many, touches what is idle, opens what minSize lacks. */
	private void check() {
		List<Session> old = new ArrayList<>();
		List<Session> quiet = new ArrayList<>();
		long now = System.nanoTime();
		lock.lock();
		try {
			int total = idle.size() + busy;
			for (Iterator<Session> it = idle.iterator(); it.hasNext();) {
				Session session = it.next();
				boolean spare = total - old.size() > min;
				if (now - session.created >= lifetime || (spare && now - session.used >= idleTime)) {
					old.add(session);
					it.remove();
				} else if (now - session.heard >= period / 2 && busy < max) {
					busy++; // checked as a lease is
					quiet.add(session);
					it.remove();
				}
			}
		} finally {
			lock.unlock();
		}
		old.forEach(session -> discard(session, false));
		List<Thread> asking = new ArrayList<>(); // side by side: one that hangs keeps no other from a lease
		for (Session session : quiet) {
			Thread ask = new Thread(() -> ask(session), "acl-pool-ask");
			ask.setDaemon(true);
			ask.start();
			asking.add(ask);
		}
		for (Thread ask : asking) {
			try {
				ask.join();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt(); // the pool's close
				return;
			}
		}
		while (true) {
			lock.lock();
			try {
				if (closed || idle.size() + busy >= min) {
					return;
				}
				busy++;
			} finally {
				lock.unlock();
			}
			try {
				Session session = open();
				give(session, false);
			} catch (SQLException | RuntimeException e) {
				LOG.log(Level.FINE, "a pooled session could not be opened", e); // the next check tries again
				free();
				return;
			}
		}
	}

	/** Touches a session taken out of the idle ones, and puts it back when it answers. */
	private void ask(Session session) {
		boolean answered = session.answers(TimeUnit.SECONDS.toMillis(10));
		boolean kept;
		lock.lock();
		try {
			kept = answered && !closed;
			if (kept) {
				idle.addFirst(session);
			}
		} finally {
			lock.unlock();
		}
		if (!kept) {
			discard(session, !answered);
		}
		free();
	}

	/** What the pool has and has done. */
	public Stats stats() {
		lock.lock();
		try {
			return new Stats(idle.size() + busy, idle.size(), busy, max, acquires, actingAcquires, waitedAcquires,
			    Duration.ofNanos(waitedNanos), affinityHits, opened, replaced, exchanger == null ? 0 : exchanger.made.get());
		} finally {
			lock.unlock();
		}
	}

	/** Ends the idle sessions; a leased one ends when its connection is closed. */
	@Override
	public void close() {
		List<Session> ending;
		lock.lock();
		try {
			if (closed) {
				return;
			}
			closed = true;
			ending = new ArrayList<>(idle);
			idle.clear();
			freed.signalAll();
		} finally {
			lock.unlock();
		}
		keeper.interrupt();
		ending.forEach(session -> discard(session, false));
	}

	// --- DataSource

	/** The pool's principal is the builder's. */
	@Override
	public Connection getConnection(String username, String password) throws SQLException {
		throw new SQLFeatureNotSupportedException("duckdb-acl: a pool's principal is named by its builder");
	}

	@Override
	public PrintWriter getLogWriter() {
		return null;
	}

	@Override
	public void setLogWriter(PrintWriter out) throws SQLException {
		throw new SQLFeatureNotSupportedException("duckdb-acl: a pool logs by java.util.logging");
	}

	@Override
	public void setLoginTimeout(int seconds) throws SQLException {
		throw new SQLFeatureNotSupportedException("duckdb-acl: connectionTimeout is the builder's");
	}

	@Override
	public int getLoginTimeout() {
		return (int) TimeUnit.NANOSECONDS.toSeconds(timeout);
	}

	@Override
	public Logger getParentLogger() {
		return LOG;
	}

	@Override
	public <T> T unwrap(Class<T> iface) throws SQLException {
		if (iface.isInstance(this)) {
			return iface.cast(this);
		}
		throw new SQLException("duckdb-acl: not a wrapper for " + iface.getName());
	}

	@Override
	public boolean isWrapperFor(Class<?> iface) {
		return iface.isInstance(this);
	}

	private final class Acting implements DataSource {
		private final ActAs user;

		Acting(ActAs user) {
			this.user = user;
		}

		@Override
		public Connection getConnection() throws SQLException {
			return AclPool.this.getConnection(user);
		}

		@Override
		public Connection getConnection(String username, String password) throws SQLException {
			return AclPool.this.getConnection(username, password);
		}

		@Override
		public PrintWriter getLogWriter() {
			return null;
		}

		@Override
		public void setLogWriter(PrintWriter out) throws SQLException {
			AclPool.this.setLogWriter(out);
		}

		@Override
		public void setLoginTimeout(int seconds) throws SQLException {
			AclPool.this.setLoginTimeout(seconds);
		}

		@Override
		public int getLoginTimeout() {
			return AclPool.this.getLoginTimeout();
		}

		@Override
		public Logger getParentLogger() {
			return LOG;
		}

		@Override
		public <T> T unwrap(Class<T> iface) throws SQLException {
			if (iface.isInstance(this)) {
				return iface.cast(this);
			}
			throw new SQLException("duckdb-acl: not a wrapper for " + iface.getName());
		}

		@Override
		public boolean isWrapperFor(Class<?> iface) {
			return iface.isInstance(this);
		}
	}
}
