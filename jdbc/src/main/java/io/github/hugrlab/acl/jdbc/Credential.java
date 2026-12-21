package io.github.hugrlab.acl.jdbc;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * Where a secret or a workload's token is read - never its value (acl-clients spec 018): read again at each sign-in, so
 * what rotates it (the kubelet, Vault's agent, a cloud) needs no restart of the service.
 */
public final class Credential {
	private final String name;
	private final Callable<String> read;

	private Credential(String name, Callable<String> read) {
		this.name = name;
		this.read = read;
	}

	/** A file: a Kubernetes projected token, a SPIFFE JWT-SVID, a secret Vault renders. */
	public static Credential file(Path path) {
		Objects.requireNonNull(path, "path");
		return new Credential("the file " + path, () -> Files.readString(path).trim());
	}

	/** An environment variable - for a developer's machine. */
	public static Credential env(String variable) {
		Objects.requireNonNull(variable, "variable");
		return new Credential("the variable " + variable, () -> System.getenv(variable));
	}

	/** The Google service account's identity token for an audience. */
	public static Credential gcp(String audience) {
		Objects.requireNonNull(audience, "audience");
		return new Credential("the GCP metadata server", () -> {
			String host = System.getenv("GCE_METADATA_HOST");
			return metadata("http://" + (blank(host) ? "metadata.google.internal" : host)
			                    + "/computeMetadata/v1/instance/service-accounts/default/identity?format=full&audience="
			                    + Http.encode(audience),
			    "Metadata-Flavor", "Google");
		});
	}

	/**
	 * The managed identity's Entra token for an application (its App ID URI or client id).
	 *
	 * @param clientId picks a user-assigned identity; null is the only one
	 */
	public static Credential azure(String resource, String clientId) {
		Objects.requireNonNull(resource, "resource");
		return new Credential("the Azure managed identity endpoint", () -> {
			String query = "?resource=" + Http.encode(resource) + (blank(clientId) ? "" : "&client_id=" + Http.encode(clientId));
			String own = System.getenv("IDENTITY_ENDPOINT");
			String body = blank(own) ? metadata("http://169.254.169.254/metadata/identity/oauth2/token" + query
			                                        + "&api-version=2018-02-01", "Metadata", "true")
			                         : metadata(own + query + "&api-version=2019-08-01", "X-IDENTITY-HEADER",
			                               String.valueOf(System.getenv("IDENTITY_HEADER")));
			Object token = Http.parse(body.getBytes(StandardCharsets.UTF_8)).get("access_token");
			return token == null ? null : token.toString();
		});
	}

	/**
	 * Any other source, asked at each sign-in - AWS's web identity token by its SDK, for one.
	 *
	 * @param name what an error calls it; never the credential
	 */
	public static Credential from(String name, Callable<String> read) {
		return new Credential(Objects.requireNonNull(name, "name"), Objects.requireNonNull(read, "read"));
	}

	String read() throws AuthException {
		String value;
		try {
			value = read.call();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AuthException("could not read " + name, e);
		} catch (Exception e) {
			throw new AuthException("could not read " + name + " (" + e.getClass().getSimpleName() + ")", e);
		}
		if (blank(value)) {
			throw new AuthException(name + " holds no credential");
		}
		return value.strip();
	}

	private static String metadata(String url, String header, String value) throws IOException, InterruptedException {
		HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).connectTimeout(Duration.ofSeconds(10))
		                              .followRedirects(HttpClient.Redirect.NEVER).build();
		HttpResponse<String> answer = client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
		                                              .header(header, value).build(),
		    HttpResponse.BodyHandlers.ofString());
		if (answer.statusCode() != 200) {
			throw new IOException("HTTP " + answer.statusCode());
		}
		return answer.body().trim();
	}

	private static boolean blank(String s) {
		return s == null || s.isBlank();
	}

	@Override
	public String toString() {
		return name;
	}
}
