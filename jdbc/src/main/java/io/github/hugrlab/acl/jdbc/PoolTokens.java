package io.github.hugrlab.acl.jdbc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** The tokens a pool sends: its own, renewed ahead of their end, and its users', exchanged when they are not the platform's. */
final class PoolTokens {
	private PoolTokens() {
	}

	/** Whether a header can carry the token: printable ASCII, and no space. */
	static boolean isSendable(String token) {
		return token != null && !token.isEmpty() && token.chars().allMatch(c -> c > 0x20 && c < 0x7f);
	}

	/** The failure of an attempt others waited for is theirs too: with the provider down they do not try in turn. */
	private static void share(SQLException failure, long failedAt, long asked) throws SQLException {
		if (failure != null && failedAt - asked >= 0) {
			PoolError meaning = PoolError.of(failure);
			throw meaning != null ? new PoolException(meaning, failure.getMessage(), failure)
			                      : new SQLException(failure.getMessage(), failure.getSQLState(), failure);
		}
	}

	interface Source {
		String get() throws SQLException;
	}

	interface Fetch {
		Tokens fetch() throws SQLException;
	}

	/** One renewal at a time; a token that still works is served meanwhile, and when a renewal fails. */
	static final class Renewing implements Source {
		private static final long RETRY_SECONDS = 5;
		private static final long UNKNOWN_KEPT_SECONDS = 60; // a token that does not say its end

		private final Fetch fetch;
		private final long keptSeconds; // before the source is read again; 0: until the token's end nears
		private final ReentrantLock turn = new ReentrantLock();
		private volatile Tokens current;
		private volatile long end;
		private volatile long renewAt;
		private SQLException failure; // under the turn, as its time
		private long failedAt;

		Renewing(long keptSeconds, Fetch fetch) {
			this.keptSeconds = keptSeconds;
			this.fetch = fetch;
		}

		@Override
		public String get() throws SQLException {
			long now = Flows.now();
			Tokens t = current;
			if (t != null && now < renewAt) {
				return t.accessToken();
			}
			boolean works = t != null && now < end;
			long asked = System.nanoTime();
			if (works) {
				if (!turn.tryLock()) {
					return t.accessToken();
				}
			} else {
				turn.lock();
			}
			try {
				now = Flows.now();
				if (current != null && now < renewAt) {
					return current.accessToken();
				}
				share(failure, failedAt, asked);
				Tokens fresh;
				try {
					fresh = fetch.fetch();
				} catch (SQLException e) {
					if (current != null && now < end) {
						renewAt = Math.min(end, now + RETRY_SECONDS);
						return current.accessToken();
					}
					failure = e;
					failedAt = System.nanoTime();
					throw e;
				}
				long until = fresh.expiresAt() > 0 ? fresh.expiresAt() : now + UNKNOWN_KEPT_SECONDS;
				long at = renewal(now, until);
				failure = null;
				current = fresh;
				end = until;
				renewAt = keptSeconds > 0 ? Math.min(at, now + keptSeconds) : at;
				return fresh.accessToken();
			} finally {
				turn.unlock();
			}
		}
	}

	/** A fifth of the lifetime before the end, a minute at most. */
	static long renewal(long now, long end) {
		return end - Math.min(60, Math.max(0, end - now) / 5);
	}

	/** Exchanges users' tokens (RFC 8693); what it exchanged is kept in memory, by a hash of the user's token. */
	static final class Exchanger {
		private static final int MOST = 1024;

		interface Form {
			void prove(Map<String, String> form) throws SQLException;
		}

		private static final class Kept {
			Tokens tokens; // guarded by the entry: one exchange of a token at a time
			long until;
			SQLException failure;
			long failedAt;
		}

		private final PoolIdp idp;
		private final Map<String, String> fixed;
		private final Form proof;
		private final Map<String, Kept> entries = new LinkedHashMap<>(16, 0.75f, true) {
			private static final long serialVersionUID = 1L;

			@Override
			protected boolean removeEldestEntry(Map.Entry<String, Kept> eldest) {
				return size() > MOST;
			}
		};
		final AtomicLong made = new AtomicLong();

		Exchanger(PoolIdp idp, Map<String, String> fixed, Form proof) {
			this.idp = idp;
			this.fixed = fixed;
			this.proof = proof;
		}

		String exchange(String userToken) throws SQLException {
			long end = Tokens.ofBearer(userToken).expiresAt();
			if (end > 0 && Flows.now() >= end) {
				throw new PoolException(PoolError.USER_TOKEN, "the user's token has expired", null);
			}
			long asked = System.nanoTime();
			Kept entry;
			synchronized (entries) {
				entry = entries.computeIfAbsent(sha256(userToken), k -> new Kept());
			}
			synchronized (entry) {
				long now = Flows.now();
				if (entry.tokens != null && now < entry.until) {
					return entry.tokens.accessToken();
				}
				share(entry.failure, entry.failedAt, asked);
				Map<String, String> form = new LinkedHashMap<>(fixed);
				form.put("grant_type", "urn:ietf:params:oauth:grant-type:token-exchange");
				form.put("subject_token", userToken);
				Tokens fresh;
				try {
					proof.prove(form);
					fresh = idp.grant(form, "the token exchange", PoolError.EXCHANGE);
				} catch (SQLException e) {
					entry.failure = e;
					entry.failedAt = System.nanoTime();
					throw e;
				}
				entry.failure = null;
				long until = fresh.expiresAt() > 0 ? fresh.expiresAt() : now + Renewing.UNKNOWN_KEPT_SECONDS;
				if (end > 0) {
					until = Math.min(until, end);
				}
				entry.tokens = new Tokens(fresh.accessToken(), fresh.expiresAt(), null, 0);
				entry.until = renewal(now, until);
				made.incrementAndGet();
				return entry.tokens.accessToken();
			}
		}
	}

	/** Whom a token names, unverified - the node verifies it; null when it does not say. */
	record User(String issuer, String subject) {
		static User of(String token) {
			String[] parts = token.split("\\.");
			if (parts.length != 3) {
				return null;
			}
			try {
				Map<String, Object> claims = Http.parse(Base64.getUrlDecoder().decode(parts[1]));
				Object subject = claims.get("sub");
				Object issuer = claims.get("iss");
				return subject == null ? null : new User(issuer == null ? parts[0] : issuer.toString(), subject.toString());
			} catch (IllegalArgumentException | java.io.IOException e) {
				return null;
			}
		}
	}

	private static String sha256(String text) {
		try {
			return java.util.HexFormat.of().formatHex(
			    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
