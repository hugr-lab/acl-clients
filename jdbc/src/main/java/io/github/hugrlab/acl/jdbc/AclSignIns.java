package io.github.hugrlab.acl.jdbc;

import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The sign-ins a node offers (acl-clients spec 014), for a tool that lets the user pick one: the issuers its door
 * trusts and their clients, as the door's discovery names them (duckdb-acl spec 064). A browser or device sign-in
 * names its choice with the connection's {@code issuer} and {@code client} properties ({@link Issuer#key()},
 * {@link Client#name()}); a password sign-in is the node's and needs no choice.
 */
public final class AclSignIns {
	private AclSignIns() {
	}

	/** A client of an issuer the door lets a driver sign in as, and the flows it runs there. */
	public record Client(String name, String clientId, List<String> flows) {
	}

	/** An issuer the door trusts. */
	public record Issuer(String name, String url, List<Client> clients) {
		/** How a connection's {@code issuer} property names it: the door's name for it, else its URL. */
		public String key() {
			return name != null && !name.isEmpty() ? name : url;
		}
	}

	/**
	 * What the door at {@code url} offers, asked with the connection's TLS settings in {@code info}. An older door that
	 * predates discovery answers an empty list.
	 *
	 * @throws SQLException the door could not be reached, or its certificate is not trusted (SQLSTATE 28000)
	 */
	public static List<Issuer> discover(String url, Properties info) throws SQLException {
		return discover(new FlightDiscovery(), url, info);
	}

	static List<Issuer> discover(Discovery discovery, String url, Properties info) throws SQLException {
		AclConfig config = AclConfig.parse(url, info);
		try {
			List<Issuer> out = new ArrayList<>();
			for (DoorIssuer issuer : discovery.discover(config)) {
				List<Client> clients = new ArrayList<>();
				for (DoorIssuer.DoorClient client : issuer.clients()) {
					clients.add(new Client(client.name(), client.clientId(), client.flows()));
				}
				out.add(new Issuer(issuer.name(), issuer.issuer(), List.copyOf(clients)));
			}
			return List.copyOf(out);
		} catch (UntrustedDoorException e) {
			throw new AuthException(e.getMessage(), e);
		} catch (IOException e) {
			throw new SQLException("duckdb-acl: " + e.getMessage(), "08001", e);
		}
	}
}
