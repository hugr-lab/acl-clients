package org.jkiss.dbeaver.ext.acl.model;

import java.util.List;
import java.util.Locale;

/**
 * How a connection signs in (acl-clients spec 015): the Main page's choice, kept as the provider property
 * {@link AclDataSource#PROP_SIGN_IN_MODE} and handed to the driver as its {@code flow} / {@code account}.
 */
public enum SignInMode {
	/** No property: a user name and password at the node (its own user first, then an IdP's), else the browser. */
	AUTO("Automatic: a user name and password at the node, else the browser", null, null, List.of("authcode", "device")),
	/** The IdP's own page; a user name and password are not used. */
	BROWSER("In the browser, at an identity provider", "authcode", null, List.of("authcode", "device")),
	/** A user of the node's own: the password never reaches an identity provider (duckdb-acl spec 206). */
	NATIVE("As a user of the node (user name and password)", "password", "native", List.of()),
	/** An identity provider's account: the node runs that provider's password sign-in, the one picked here. */
	IDP("With an identity provider's account (user name and password)", "password", "idp", List.of("password"));

	public final String label;
	/** The driver's {@code flow}, or null to leave it to the driver. */
	public final String flow;
	/** The driver's {@code account}, or null. */
	public final String account;
	/** The flows of the clients the picker offers; none: no picker. */
	public final List<String> flows;

	SignInMode(String label, String flow, String account, List<String> flows) {
		this.label = label;
		this.flow = flow;
		this.account = account;
		this.flows = flows;
	}

	/** Whether the identity provider picker applies. */
	public boolean picksProvider() {
		return !flows.isEmpty();
	}

	/** As the provider property keeps it (none for AUTO). */
	public String key() {
		return this == AUTO ? null : name().toLowerCase(Locale.ROOT);
	}

	/** A saved value, read back; anything else is AUTO. */
	public static SignInMode of(String saved) {
		if (saved != null) {
			for (SignInMode mode : values()) {
				if (saved.equalsIgnoreCase(mode.name())) {
					return mode;
				}
			}
		}
		return AUTO;
	}
}
