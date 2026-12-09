package org.jkiss.dbeaver.ext.acl.model;

import io.github.hugrlab.acl.jdbc.AclSignIns;

import java.util.ArrayList;
import java.util.List;

/**
 * One identity provider and client the connection may sign in with in a browser or with a device code (acl-clients
 * spec 014), as the Main page's picker lists it: the driver properties {@code issuer} and {@code client} it sets, and
 * its label. A user name and password need no choice: the node signs in its own user, or an account of an IdP it
 * signs in.
 */
public record SignInChoice(String issuer, String client, String label) {
	/** The picker's first entry: no property set, the driver takes the first the node offers. */
	public static final String NODE_DEFAULT = "The node's first";

	/** The sign-ins the driver runs itself. */
	private static final List<String> DRIVER_FLOWS = List.of("authcode", "device");

	/** Every client of every issuer that runs a browser or device sign-in; an issuer without clients as itself. */
	public static List<SignInChoice> offered(List<AclSignIns.Issuer> issuers) {
		return offered(issuers, DRIVER_FLOWS);
	}

	/**
	 * Every client of every issuer that runs one of {@code wanted} (spec 015: the password clients for an identity
	 * provider's account); an issuer without clients as itself.
	 */
	public static List<SignInChoice> offered(List<AclSignIns.Issuer> issuers, List<String> wanted) {
		List<SignInChoice> out = new ArrayList<>();
		for (AclSignIns.Issuer issuer : issuers) {
			boolean any = false;
			for (AclSignIns.Client client : issuer.clients()) {
				List<String> flows = client.flows().stream().filter(wanted::contains).toList();
				if (flows.isEmpty() || client.name() == null || client.name().isEmpty()) {
					continue;
				}
				any = true;
				// an issuer's own client (CREATE ISSUER ... CLIENT ID) is named as the issuer: said once
				String who = client.name().equals(issuer.key()) ? issuer.key() : issuer.key() + " - " + client.name();
				out.add(new SignInChoice(issuer.key(), client.name(), who + " (" + String.join(", ", flows) + ")"));
			}
			if (!any && issuer.clients().isEmpty()) {
				out.add(new SignInChoice(issuer.key(), null, issuer.key()));
			}
		}
		return out;
	}

	/** What a connection saved before the node was asked: shown as it is, so saving the page keeps it. */
	public static SignInChoice saved(String issuer, String client) {
		if (issuer == null || issuer.isEmpty()) {
			return null;
		}
		return new SignInChoice(issuer, client == null || client.isEmpty() ? null : client,
		    issuer + (client == null || client.isEmpty() ? "" : " - " + client));
	}

	/** The same driver properties. */
	public boolean sameAs(SignInChoice other) {
		return other != null && issuer.equals(other.issuer)
		       && (client == null ? other.client == null : client.equals(other.client));
	}
}
