package org.jkiss.dbeaver.ext.acl.model;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.hugrlab.acl.jdbc.AclSignIns;
import java.util.List;
import java.util.Map;

import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.junit.Test;

/** Spec 015: the Main page's sign-in mode, as the driver gets it. */
public class SignInModeTest {
	private static Map<String, String> toTheDriver(SignInMode mode) {
		DBPConnectionConfiguration configuration = new DBPConnectionConfiguration();
		if (mode.key() != null) {
			configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_MODE, mode.key());
		}
		configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_ISSUER, "kc");
		configuration.setProviderProperty(AclDataSource.PROP_SIGN_IN_CLIENT, "desktop");
		return AclDataSource.internalProperties(configuration);
	}

	@Test
	public void eachModeIsTheDriversFlowAndAccount() {
		assertEquals("automatic: the driver decides, the provider picked for its browser sign-in",
		    Map.of("issuer", "kc", "client", "desktop"), toTheDriver(SignInMode.AUTO));
		assertEquals(Map.of("flow", "authcode", "issuer", "kc", "client", "desktop"), toTheDriver(SignInMode.BROWSER));
		assertEquals("a user of the node names no provider", Map.of("flow", "password", "account", "native"),
		    toTheDriver(SignInMode.NATIVE));
		assertEquals(Map.of("flow", "password", "account", "idp", "issuer", "kc", "client", "desktop"),
		    toTheDriver(SignInMode.IDP));
	}

	@Test
	public void aSavedModeReadsBack() {
		for (SignInMode mode : SignInMode.values()) {
			assertEquals(mode, SignInMode.of(mode.key()));
		}
		assertNull("automatic is no property", SignInMode.AUTO.key());
		assertEquals(SignInMode.AUTO, SignInMode.of("someone"));
		assertFalse(SignInMode.NATIVE.picksProvider());
		assertTrue(SignInMode.IDP.picksProvider());
	}

	@Test
	public void anIdentityProvidersAccountIsPickedAmongThePasswordClients() {
		List<AclSignIns.Issuer> offered = List.of(new AclSignIns.Issuer("kc", "https://kc", List.of(
		    new AclSignIns.Client("desktop", "acl-desktop", List.of("authcode", "device")),
		    new AclSignIns.Client("door", "acl-door", List.of("password")))));
		assertEquals(List.of(new SignInChoice("kc", "door", "kc - door (password)")),
		    SignInChoice.offered(offered, SignInMode.IDP.flows));
		assertEquals(List.of(new SignInChoice("kc", "desktop", "kc - desktop (authcode, device)")),
		    SignInChoice.offered(offered, SignInMode.BROWSER.flows));
	}
}
