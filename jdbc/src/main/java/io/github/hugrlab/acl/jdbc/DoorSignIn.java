package io.github.hugrlab.acl.jdbc;

import java.io.IOException;

/**
 * The node's password sign-in (duckdb-acl specs 064 and 192): the user name and password go to the door, which signs
 * in a native user of the node, else runs the IdP's password grant as its own client, and answers a bearer.
 */
interface DoorSignIn {
	/**
	 * The bearer the door answered for {@code config}'s user and password.
	 *
	 * @throws AuthException the door refused the sign-in (its reason, never the password)
	 * @throws IOException the door could not be reached, or its certificate is not trusted
	 *     ({@link UntrustedDoorException})
	 */
	String signIn(AclConfig config) throws AuthException, IOException;
}
