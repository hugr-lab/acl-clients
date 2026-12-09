package io.github.hugrlab.acl.jdbc;

import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightClient;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.FlightClientMiddleware;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.flight.Location;
import org.apache.arrow.driver.jdbc.shaded.org.apache.arrow.memory.BufferAllocator;

import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * A Flight client to the door, for the calls the driver makes before Arrow's JDBC connection exists: discovery and the
 * password sign-in. The connection's TLS settings, as Arrow's driver reads them. The Flight client is the one Arrow's
 * JDBC driver carries (shaded) - pinned with the driver's version.
 */
final class FlightDoor {
	private FlightDoor() {
	}

	static FlightClient connect(AclConfig config, BufferAllocator allocator, FlightClientMiddleware.Factory... middleware)
	    throws IOException {
		Location location = config.useEncryption ? Location.forGrpcTls(config.host, config.port)
		                                         : Location.forGrpcInsecure(config.host, config.port);
		FlightClient.Builder builder = FlightClient.builder(allocator, location);
		for (FlightClientMiddleware.Factory factory : middleware) {
			builder.intercept(factory);
		}
		if (config.useEncryption) {
			if (config.disableCertificateVerification) {
				builder.verifyServer(false);
			} else if (config.tlsRootCerts != null) {
				// the builder reads the roots when it builds the client
				try (InputStream roots = new FileInputStream(config.tlsRootCerts)) {
					builder.trustedCertificates(roots);
					return builder.build();
				}
			}
		}
		return builder.build();
	}

	/** Closes a client: Arrow's close() waits for the channel, so an interrupt there is the caller's. */
	static void close(FlightClient client) throws IOException {
		try {
			client.close();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IOException("interrupted", e);
		}
	}
}
