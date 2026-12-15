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
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import org.apache.commons.codec.digest.DigestUtils;
import org.apache.commons.lang3.SystemUtils;
import org.jboss.intersmash.k8s.KubernetesConfig;
import org.jboss.intersmash.k8s.client.Kuberneteses;

import com.google.common.base.Strings;

import io.fabric8.kubernetes.client.VersionInfo;
import lombok.extern.slf4j.Slf4j;

/**
 * Class for resolving Kubernetes client binary path based on the Kubernetes cluster version, either the
 * one referenced by the configuration properties or the actual cluster one.
 *
 * Based on the configuration properties, users can configure the resolver to cache the binary client.
 */
@Slf4j
public class ClusterVersionBasedKubernetesClientBinaryPathResolver implements KubernetesClientBinaryPathResolver {
	private static final String KUBERNETES_CLIENT_BINARY_DOWNLOAD_BASE_URL = "https://dl.k8s.io";
	public static final int BINARY_DOWNLOAD_CONNECTION_TIMEOUT = 20_000;
	public static final int BINARY_DOWNLOAD_READ_TIMEOUT = 300_000;
	private static final String CHECKSUM_FILE_EXTENSION = ".sha256";
	private static final int MAX_CHECKSUM_FILE_LENGTH = 1024;
	/**
	 * Kubernetes versions as published on dl.k8s.io, e.g. {@code v1.27.3} or {@code v1.30.0-rc.1}. The version ends up
	 * in the download URL, hence it must not contain anything else.
	 */
	private static final Pattern KUBERNETES_VERSION_PATTERN = Pattern.compile("^v\\d+\\.\\d+\\.\\d+(-[0-9A-Za-z.]+)?$");
	private static final Pattern SHA256_HEX_PATTERN = Pattern.compile("^[0-9a-fA-F]{64}$");

	private final String downloadBaseUrl;
	private final HttpClient httpClient;

	public ClusterVersionBasedKubernetesClientBinaryPathResolver() {
		this(KUBERNETES_CLIENT_BINARY_DOWNLOAD_BASE_URL);
	}

	/**
	 * Only meant for testing purposes, so that the download can be pointed to a local server.
	 *
	 * @param downloadBaseUrl The base URL which the binary is going to be downloaded from
	 */
	ClusterVersionBasedKubernetesClientBinaryPathResolver(final String downloadBaseUrl) {
		this.downloadBaseUrl = Objects.requireNonNull(downloadBaseUrl);
		// default JVM trust store and hostname verification are used, redirects are followed but never from https to http
		this.httpClient = HttpClient.newBuilder()
				.connectTimeout(Duration.ofMillis(BINARY_DOWNLOAD_CONNECTION_TIMEOUT))
				.followRedirects(HttpClient.Redirect.NORMAL)
				.build();
	}

	@Override
	public String resolve() {
		// gets the cluster version from configuration
		final String configuredClusterVersion = KubernetesConfig.version();
		// priority is given to the configuration, then fallback on k8s APIs for determining the actual cluster version
		final VersionInfo clusterVersionInfo = !Strings.isNullOrEmpty(configuredClusterVersion)
				? new VersionInfo.Builder().withGitVersion(configuredClusterVersion).build()
				: Kuberneteses.admin().getKubernetesVersion();
		// is a local cache configured to be used?
		final boolean cacheEnabled = KubernetesConfig.isBinaryCacheEnabled();
		// let's compute the Kubernetes client binary path
		Path binaryPath;
		if (cacheEnabled) {
			log.debug("Trying to load Kubernetes client binary from cache");
			Path cachePath = getCachePath(clusterVersionInfo);
			binaryPath = cachePath.resolve(BINARY_NAME);
			if (Files.exists(binaryPath)) {
				// the required binary is there already, let's skip the download
				log.debug("Kubernetes client binary is already in cache: {}.", binaryPath.toAbsolutePath());
			} else {
				log.debug("Kubernetes client binary not found in cache, downloading it.");
				downloadKubernetesClient(clusterVersionInfo, binaryPath);
			}
			binaryPath = copyKubernetesClientBinaryToTemporaryRuntimeLocation(binaryPath);
		} else {
			binaryPath = ClusterVersionBasedKubernetesClientBinaryPathResolver.getRuntimeKubectl();
			log.debug("Cache is disabled, downloading Kubernetes client binary to {}.", binaryPath.toAbsolutePath());
			downloadKubernetesClient(clusterVersionInfo, binaryPath);
		}
		return binaryPath.toAbsolutePath().toString();
	}

	/**
	 * Get the proper URL for a Kubernetes client, based on required version and taking the OS into account as well.
	 *
	 * @param clusterVersion {@link VersionInfo} instance holding the required Kubernetes version.
	 * @return A string representing the required Kubernetes client URL
	 */
	private String getBinaryUrlBasedOnKubernetesVersion(final VersionInfo clusterVersion) {
		Objects.requireNonNull(clusterVersion);

		final String version = clusterVersion.getGitVersion();
		if (version == null || !KUBERNETES_VERSION_PATTERN.matcher(version).matches()) {
			throw new IllegalStateException("Refusing to download the kubectl binary for an invalid Kubernetes version: "
					+ version);
		}

		String systemType = "linux";
		String arch = "amd64";
		if (SystemUtils.IS_OS_MAC) {
			systemType = "darwin";
			if (!"amd64".equals(SystemUtils.OS_ARCH)) {
				arch = "arm64";
			}
		}
		return String.format("%s/%s/bin/%s/%s/%s", downloadBaseUrl, version, systemType, arch, BINARY_NAME);
	}

	/**
	 * Downloads the Kubernetes client binary, and makes it available at {@code binaryPath} only if its SHA-256 digest
	 * matches the one published along with the binary (i.e. the {@code .sha256} file).
	 * The binary is first downloaded to a temporary file, which is deleted if the verification fails.
	 */
	void downloadKubernetesClient(final VersionInfo clusterVersionInfo, final Path binaryPath) {
		final String url = getBinaryUrlBasedOnKubernetesVersion(clusterVersionInfo);
		Path partialFile = null;
		try {
			final String expectedDigest = fetchExpectedDigest(url + CHECKSUM_FILE_EXTENSION);
			final Path targetDir = binaryPath.toAbsolutePath().getParent();
			Files.createDirectories(targetDir);
			partialFile = Files.createTempFile(targetDir, BINARY_NAME, ".part");
			final String actualDigest = downloadAndDigest(url, partialFile);
			if (!MessageDigest.isEqual(expectedDigest.getBytes(StandardCharsets.UTF_8),
					actualDigest.getBytes(StandardCharsets.UTF_8))) {
				throw new IllegalStateException(String.format(
						"SHA-256 mismatch for the kubectl binary downloaded from %s: expected %s but got %s",
						url, expectedDigest, actualDigest));
			}
			Files.move(partialFile, binaryPath, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException ioe) {
			throw new IllegalStateException("Failed to download the kubectl binary from " + url, ioe);
		} catch (InterruptedException ie) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted while downloading the kubectl binary from " + url, ie);
		} finally {
			if (partialFile != null) {
				try {
					Files.deleteIfExists(partialFile);
				} catch (IOException e) {
					log.warn("Unable to delete the temporary file {}", partialFile, e);
				}
			}
		}
	}

	private String fetchExpectedDigest(final String checksumUrl) throws IOException, InterruptedException {
		final HttpResponse<String> response = httpClient.send(newGetRequest(checksumUrl),
				HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
		if (response.statusCode() != 200) {
			throw new IOException("Unexpected HTTP status " + response.statusCode() + " for " + checksumUrl);
		}
		final String body = response.body();
		if (body.length() > MAX_CHECKSUM_FILE_LENGTH) {
			throw new IOException("Unexpectedly large checksum file at " + checksumUrl);
		}
		// the file holds the hex digest only, but let's tolerate the "<digest>  <filename>" format as well
		final String digest = body.strip().split("\\s+")[0];
		if (!SHA256_HEX_PATTERN.matcher(digest).matches()) {
			throw new IOException("Invalid SHA-256 digest published at " + checksumUrl);
		}
		return digest.toLowerCase();
	}

	private String downloadAndDigest(final String url, final Path destination) throws IOException, InterruptedException {
		final MessageDigest digest;
		try {
			digest = MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 is not available", e);
		}
		final HttpResponse<InputStream> response = httpClient.send(newGetRequest(url),
				HttpResponse.BodyHandlers.ofInputStream());
		try (InputStream body = response.body()) {
			if (response.statusCode() != 200) {
				throw new IOException("Unexpected HTTP status " + response.statusCode() + " for " + url);
			}
			final byte[] buffer = new byte[8192];
			try (var out = Files.newOutputStream(destination)) {
				int read;
				while ((read = body.read(buffer)) != -1) {
					digest.update(buffer, 0, read);
					out.write(buffer, 0, read);
				}
			}
		}
		return HexFormat.of().formatHex(digest.digest());
	}

	private static HttpRequest newGetRequest(final String url) {
		return HttpRequest.newBuilder(URI.create(url))
				.timeout(Duration.ofMillis(BINARY_DOWNLOAD_READ_TIMEOUT))
				.GET()
				.build();
	}

	private Path copyKubernetesClientBinaryToTemporaryRuntimeLocation(final Path binaryPath) {
		Objects.requireNonNull(binaryPath);

		final Path runtimeKubectl = ClusterVersionBasedKubernetesClientBinaryPathResolver.getRuntimeKubectl();
		final Set<PosixFilePermission> permissions = Set.of(
				PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
				PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_WRITE, PosixFilePermission.GROUP_EXECUTE,
				PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE);
		try {
			Files.copy(binaryPath, runtimeKubectl, StandardCopyOption.REPLACE_EXISTING);
			Files.setPosixFilePermissions(runtimeKubectl, permissions);
		} catch (IOException e) {
			throw new IllegalStateException("Error when copying the Kubernetes client binary", e);
		}
		return runtimeKubectl;
	}

	static Path getCachePath(VersionInfo clusterVersionInfo) {
		return Paths.get(KubernetesConfig.binaryCachePath(), clusterVersionInfo.getGitVersion(),
				DigestUtils.md5Hex(clusterVersionInfo.getGitVersion()));
	}

	static Path getRuntimeKubectl() {
		return getProjectKubernetesDir().resolve(BINARY_NAME);
	}

	static Path getProjectKubernetesDir() {
		Path dir = Paths.get(LOCAL_BINARY_CLIENT_TMP_DIR);
		try {
			Files.createDirectories(dir);
		} catch (IOException ioe) {
			throw new IllegalStateException("Failed to create directory " + dir.toAbsolutePath(), ioe);
		}
		return dir;
	}
}
