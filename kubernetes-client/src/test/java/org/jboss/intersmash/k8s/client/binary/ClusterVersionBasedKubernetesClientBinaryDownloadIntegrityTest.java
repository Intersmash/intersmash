/*
 * Copyright (C) 2025 Red Hat, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jboss.intersmash.k8s.client.binary;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import org.apache.commons.lang3.SystemUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import io.fabric8.kubernetes.client.VersionInfo;

/**
 * Verifies that the kubectl binary download is integrity checked against the SHA-256 digest published along with it.
 * <p>
 * A local HTTP server bound to the loopback interface stands in for dl.k8s.io, so no network access is needed.
 * The tests only run on linux/amd64, which is the platform the download URL is computed for.
 */
public class ClusterVersionBasedKubernetesClientBinaryDownloadIntegrityTest {

	private static final String VERSION = "v1.27.3";
	private static final String BINARY_URL_PATH = "/" + VERSION + "/bin/linux/amd64/kubectl";
	private static final byte[] BINARY_CONTENT = "#!/bin/sh\necho fake kubectl\n".getBytes(StandardCharsets.UTF_8);
	private static final byte[] TAMPERED_CONTENT = "#!/bin/sh\necho malicious\n".getBytes(StandardCharsets.UTF_8);

	@TempDir
	Path tempDir;

	private HttpServer server;
	private final Map<String, byte[]> served = new ConcurrentHashMap<>();
	private ClusterVersionBasedKubernetesClientBinaryPathResolver resolver;

	@BeforeEach
	public void setUp() throws IOException {
		Assumptions.assumeTrue(SystemUtils.IS_OS_LINUX && "amd64".equals(SystemUtils.OS_ARCH),
				"This test is meant for linux amd64 only");
		server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
		server.createContext("/", exchange -> {
			final byte[] body = served.get(exchange.getRequestURI().getPath());
			if (body == null) {
				exchange.sendResponseHeaders(404, -1);
			} else {
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			}
			exchange.close();
		});
		server.start();
		resolver = new ClusterVersionBasedKubernetesClientBinaryPathResolver(
				"http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.getAddress().getPort());
	}

	@AfterEach
	public void tearDown() {
		if (server != null) {
			server.stop(0);
		}
	}

	@Test
	public void binaryIsStoredWhenDigestMatchesTest() throws IOException {
		served.put(BINARY_URL_PATH, BINARY_CONTENT);
		served.put(BINARY_URL_PATH + ".sha256", sha256Hex(BINARY_CONTENT).getBytes(StandardCharsets.UTF_8));
		final Path target = tempDir.resolve("cache").resolve("kubectl");

		resolver.downloadKubernetesClient(version(VERSION), target);

		Assertions.assertArrayEquals(BINARY_CONTENT, Files.readAllBytes(target));
		assertNoLeftovers(target);
	}

	@Test
	public void binaryIsStoredWhenChecksumFileAlsoHoldsFileNameTest() throws IOException {
		served.put(BINARY_URL_PATH, BINARY_CONTENT);
		served.put(BINARY_URL_PATH + ".sha256",
				(sha256Hex(BINARY_CONTENT).toUpperCase() + "  kubectl\n").getBytes(StandardCharsets.UTF_8));
		final Path target = tempDir.resolve("kubectl");

		resolver.downloadKubernetesClient(version(VERSION), target);

		Assertions.assertArrayEquals(BINARY_CONTENT, Files.readAllBytes(target));
	}

	@Test
	public void tamperedBinaryIsRejectedAndNotStoredTest() throws IOException {
		// the published digest is the one of the genuine binary, whilst a different content is served
		served.put(BINARY_URL_PATH, TAMPERED_CONTENT);
		served.put(BINARY_URL_PATH + ".sha256", sha256Hex(BINARY_CONTENT).getBytes(StandardCharsets.UTF_8));
		final Path target = tempDir.resolve("kubectl");

		final IllegalStateException e = Assertions.assertThrows(IllegalStateException.class,
				() -> resolver.downloadKubernetesClient(version(VERSION), target));

		Assertions.assertTrue(e.getMessage().contains("SHA-256 mismatch"), e.getMessage());
		Assertions.assertFalse(Files.exists(target), "A binary failing the integrity check must not be stored");
		assertNoLeftovers(target);
	}

	@Test
	public void existingBinaryIsNotReplacedWhenIntegrityCheckFailsTest() throws IOException {
		final Path target = tempDir.resolve("kubectl");
		Files.write(target, BINARY_CONTENT);
		served.put(BINARY_URL_PATH, TAMPERED_CONTENT);
		served.put(BINARY_URL_PATH + ".sha256", sha256Hex(BINARY_CONTENT).getBytes(StandardCharsets.UTF_8));

		Assertions.assertThrows(IllegalStateException.class,
				() -> resolver.downloadKubernetesClient(version(VERSION), target));

		Assertions.assertArrayEquals(BINARY_CONTENT, Files.readAllBytes(target));
		assertNoLeftovers(target);
	}

	@Test
	public void binaryIsNotDownloadedWhenChecksumIsMissingTest() throws IOException {
		served.put(BINARY_URL_PATH, BINARY_CONTENT);
		final Path target = tempDir.resolve("kubectl");

		Assertions.assertThrows(IllegalStateException.class,
				() -> resolver.downloadKubernetesClient(version(VERSION), target));

		Assertions.assertFalse(Files.exists(target));
		assertNoLeftovers(target);
	}

	@Test
	public void binaryIsNotDownloadedWhenChecksumIsMalformedTest() throws IOException {
		served.put(BINARY_URL_PATH, BINARY_CONTENT);
		served.put(BINARY_URL_PATH + ".sha256", "not-a-digest".getBytes(StandardCharsets.UTF_8));
		final Path target = tempDir.resolve("kubectl");

		Assertions.assertThrows(IllegalStateException.class,
				() -> resolver.downloadKubernetesClient(version(VERSION), target));

		Assertions.assertFalse(Files.exists(target));
		assertNoLeftovers(target);
	}

	@Test
	public void invalidKubernetesVersionIsRejectedBeforeAnyRequestTest() {
		final Path target = tempDir.resolve("kubectl");
		for (String invalid : new String[] { "../../evil", "v1.27.3/../../x", "v1.27", "1.27.3", "v1.27.3?x=y", "" }) {
			Assertions.assertThrows(IllegalStateException.class,
					() -> resolver.downloadKubernetesClient(version(invalid), target),
					"Version should have been rejected: " + invalid);
		}
		Assertions.assertFalse(Files.exists(target));
	}

	private static VersionInfo version(String gitVersion) {
		return new VersionInfo.Builder().withGitVersion(gitVersion).build();
	}

	private static String sha256Hex(byte[] content) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

	/** No temporary ".part" files must be left behind next to the target. */
	private static void assertNoLeftovers(Path target) throws IOException {
		final Path dir = target.toAbsolutePath().getParent();
		if (Files.isDirectory(dir)) {
			try (Stream<Path> files = Files.list(dir)) {
				Assertions.assertTrue(files.noneMatch(p -> p.getFileName().toString().endsWith(".part")),
						"Temporary download files should have been removed");
			}
		}
	}
}
