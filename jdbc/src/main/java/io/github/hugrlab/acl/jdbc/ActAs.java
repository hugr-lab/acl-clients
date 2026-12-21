package io.github.hugrlab.acl.jdbc;

import java.util.Objects;
import java.util.function.Supplier;

/** The user a lease of an {@link AclPool} acts for: the user's token, sent with every call the lease makes. */
public final class ActAs {
	private final Supplier<String> token;

	private ActAs(Supplier<String> token) {
		this.token = token;
	}

	/** The user's token. An empty one is refused at the lease, never the pool's own rights. */
	public static ActAs token(String token) {
		return new ActAs(() -> token);
	}

	/** The user's current token, asked before each call: a lease may outlive a token. */
	public static ActAs token(Supplier<String> token) {
		return new ActAs(Objects.requireNonNull(token, "token"));
	}

	String current() throws PoolException {
		String value = token.get();
		if (value == null || value.isBlank()) {
			throw new PoolException(PoolError.USER_TOKEN, "the user's token is empty", null);
		}
		if (!PoolTokens.isSendable(value)) {
			throw new PoolException(PoolError.USER_TOKEN, "the user's token has a character no token has", null);
		}
		long end = Tokens.ofBearer(value).expiresAt();
		if (end > 0 && Flows.now() >= end) {
			throw new PoolException(PoolError.USER_TOKEN, "the user's token has expired", null);
		}
		return value;
	}

	@Override
	public String toString() {
		return "ActAs"; // never the token
	}
}
