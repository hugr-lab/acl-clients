package org.jkiss.dbeaver.ext.acl.model;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.hugrlab.acl.jdbc.AclSignIns;
import java.util.List;

import org.junit.Test;

/** The Main page's identity provider picker (acl-clients spec 014). */
public class SignInChoiceTest {
	private static AclSignIns.Client client(String name, String... flows) {
		return new AclSignIns.Client(name, name + "-id", List.of(flows));
	}

	@Test
	public void everyClientThatRunsABrowserOrDeviceSignIn() {
		List<SignInChoice> offered = SignInChoice.offered(List.of(
		    new AclSignIns.Issuer("kc", "https://kc/realms/x",
		        List.of(client("desktop", "password", "authcode", "device"), client("batch", "password"))),
		    new AclSignIns.Issuer(null, "https://login.example/tenant", List.of(client("tool", "device")))));
		assertEquals(2, offered.size());
		assertEquals(new SignInChoice("kc", "desktop", "kc - desktop (authcode, device)"), offered.get(0));
		assertEquals("an issuer the door names no name for is named by its URL",
		    new SignInChoice("https://login.example/tenant", "tool", "https://login.example/tenant - tool (device)"),
		    offered.get(1));
	}

	@Test
	public void anIssuersOwnClientIsNamedOnce() {
		String url = "http://localhost:18070/realms/acl-dev";
		List<SignInChoice> offered = SignInChoice.offered(
		    List.of(new AclSignIns.Issuer(url, url, List.of(new AclSignIns.Client(url, "acl-desktop", List.of("authcode"))))));
		assertEquals(List.of(new SignInChoice(url, url, url + " (authcode)")), offered);
	}

	@Test
	public void anIssuerWithoutClientsIsOfferedAsItself() {
		List<SignInChoice> offered = SignInChoice.offered(List.of(new AclSignIns.Issuer("kc", "https://kc", List.of())));
		assertEquals(List.of(new SignInChoice("kc", null, "kc")), offered);
		assertTrue("a client that runs only the password grant is the node's to run, not a choice here",
		    SignInChoice.offered(List.of(new AclSignIns.Issuer("kc", "https://kc", List.of(client("batch", "password")))))
		        .isEmpty());
	}

	@Test
	public void whatAConnectionSavedIsShownAsItIs() {
		assertNull(SignInChoice.saved(null, "desktop"));
		assertNull(SignInChoice.saved("", null));
		SignInChoice saved = SignInChoice.saved("kc", "desktop");
		assertEquals("kc - desktop", saved.label());
		assertTrue(saved.sameAs(new SignInChoice("kc", "desktop", "kc - desktop (authcode, device)")));
		assertFalse(saved.sameAs(new SignInChoice("kc", "tool", "kc - tool (device)")));
		assertTrue(SignInChoice.saved("kc", "").sameAs(new SignInChoice("kc", null, "kc")));
	}
}
