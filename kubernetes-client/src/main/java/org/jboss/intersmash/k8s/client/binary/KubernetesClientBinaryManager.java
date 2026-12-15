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

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.jboss.intersmash.k8s.KubernetesConfig;
import org.jboss.intersmash.k8s.client.Kuberneteses;

import io.fabric8.kubernetes.api.model.AuthInfo;
import io.fabric8.kubernetes.api.model.Cluster;
import io.fabric8.kubernetes.api.model.ConfigBuilder;
import io.fabric8.kubernetes.api.model.Context;
import io.fabric8.kubernetes.api.model.NamedAuthInfoBuilder;
import io.fabric8.kubernetes.api.model.NamedClusterBuilder;
import io.fabric8.kubernetes.api.model.NamedContextBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.extern.slf4j.Slf4j;

@Slf4j
public class KubernetesClientBinaryManager {
	private final String kubernetesClientBinaryPath;

	KubernetesClientBinaryManager(final String kubernetesClientBinaryPath) {
		this.kubernetesClientBinaryPath = kubernetesClientBinaryPath;
	}

	public String getBinaryPath() {
		return kubernetesClientBinaryPath;
	}

	public KubernetesClientBinary masterBinary(final String namespace) {
		Objects.requireNonNull(namespace);

		return getBinary(KubernetesConfig.masterToken(), KubernetesConfig.masterUsername(), KubernetesConfig.masterPassword(),
				KubernetesConfig.masterKubeconfig(), namespace);
	}

	public KubernetesClientBinary adminBinary(final String namespace) {
		Objects.requireNonNull(namespace);

		return getBinary(KubernetesConfig.adminToken(), KubernetesConfig.adminUsername(), KubernetesConfig.adminPassword(),
				KubernetesConfig.adminKubeconfig(), namespace);
	}

	private KubernetesClientBinary getBinary(final String token, final String username, final String password,
			final String kubeconfig,
			String namespace) {
		String configPath = createUniqueKubernetesConfigFolder().resolve("kube.config").toAbsolutePath().toString();
		KubernetesClientBinary kubernetesClientBinary;

		if (StringUtils.isNotEmpty(token) || StringUtils.isNotEmpty(username)) {
			// If we are using a token or username/password, we write a kubeconfig that only the current user can read:
			// kubectl has no "login" command and credentials must not be passed as process arguments.
			writeKubeconfig(Paths.get(configPath), KubernetesConfig.url(), token, username, password, namespace);
			kubernetesClientBinary = new KubernetesClientBinary(Kuberneteses.getBinaryPath(), configPath);
		} else {
			// If we are using an existing kubeconfig (or a default kubeconfig), we copy the original kubeconfig
			final Path actualConfigPath = Paths.get(configPath);
			if (StringUtils.isNotEmpty(kubeconfig)) {
				// flatten kubeconfig in case it contains certs/keys
				try {
					Files.write(actualConfigPath,
							Arrays.asList(new KubernetesClientBinary(Kuberneteses.getBinaryPath(), null)
									.execute("config", "view", "--kubeconfig", kubeconfig, "--flatten")),
							StandardCharsets.UTF_8);
				} catch (IOException e) {
					throw new IllegalStateException("Couldn't create a copy of an existing Kubernetes configuration file", e);
				}
			} else {
				// We copy the default ~/.kube/config
				File defaultKubeConfig = Paths.get(getHomeDir(), ".kube", "config").toFile();
				if (defaultKubeConfig.isFile()) {
					try {
						Files.write(actualConfigPath,
								Arrays.asList(new KubernetesClientBinary(Kuberneteses.getBinaryPath(), null)
										.execute("config", "view", "--kubeconfig", defaultKubeConfig.getAbsolutePath(),
												"--flatten")),
								StandardCharsets.UTF_8);
					} catch (IOException e) {
						throw new IllegalStateException("Couldn't create a copy of the default Kubernetes configuration file",
								e);
					}
				} else {
					throw new IllegalStateException(defaultKubeConfig.getAbsolutePath()
							+ " does not exist and no other Kubernetes master option specified");
				}
			}
			kubernetesClientBinary = new KubernetesClientBinary(Kuberneteses.getBinaryPath(), configPath);
		}

		if (StringUtils.isNotEmpty(namespace)) {
			kubernetesClientBinary.namespace(namespace);
		}

		return kubernetesClientBinary;
	}

	static final String KUBECONFIG_NAME = "intersmash";

	/**
	 * Writes a kubeconfig with the given credentials, readable and writable only by the current user. It honours the TLS
	 * settings, see {@link KubernetesConfig#isTlsInsecure()} and {@link KubernetesConfig#caCertFile()}: when TLS verification
	 * is enabled and no CA certificate is configured, kubectl uses the system trust store.
	 *
	 * @param kubeconfigPath path of the kubeconfig file, which must not exist yet
	 * @param url URL of the Kubernetes API server
	 * @param token bearer token, used if not empty
	 * @param username username, used with the password if no token is given
	 * @param password password
	 * @param namespace default namespace of the context, can be empty
	 */
	static void writeKubeconfig(final Path kubeconfigPath, final String url, final String token, final String username,
			final String password, final String namespace) {
		final Cluster cluster = new Cluster();
		cluster.setServer(url);
		if (KubernetesConfig.isTlsInsecure()) {
			cluster.setInsecureSkipTlsVerify(true);
		} else if (StringUtils.isNotEmpty(KubernetesConfig.caCertFile())) {
			cluster.setCertificateAuthority(Paths.get(KubernetesConfig.caCertFile()).toAbsolutePath().toString());
		}

		final AuthInfo user = new AuthInfo();
		if (StringUtils.isNotEmpty(token)) {
			user.setToken(token);
		} else {
			user.setUsername(username);
			user.setPassword(password);
		}

		final Context context = new Context();
		context.setCluster(KUBECONFIG_NAME);
		context.setUser(KUBECONFIG_NAME);
		if (StringUtils.isNotEmpty(namespace)) {
			context.setNamespace(namespace);
		}

		final io.fabric8.kubernetes.api.model.Config kubeconfig = new ConfigBuilder()
				.withApiVersion("v1")
				.withKind("Config")
				.addToClusters(new NamedClusterBuilder().withName(KUBECONFIG_NAME).withCluster(cluster).build())
				.addToUsers(new NamedAuthInfoBuilder().withName(KUBECONFIG_NAME).withUser(user).build())
				.addToContexts(new NamedContextBuilder().withName(KUBECONFIG_NAME).withContext(context).build())
				.withCurrentContext(KUBECONFIG_NAME)
				.build();

		try {
			createOwnerOnlyFile(kubeconfigPath);
			Files.write(kubeconfigPath, new KubernetesSerialization().asYaml(kubeconfig).getBytes(StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new IllegalStateException("Couldn't write the Kubernetes configuration file " + kubeconfigPath, e);
		}
	}

	/**
	 * Creates an empty file that only the current user can read and write, before any content is written to it.
	 */
	private static void createOwnerOnlyFile(final Path path) throws IOException {
		if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
			final Set<PosixFilePermission> ownerOnly = PosixFilePermissions.fromString("rw-------");
			Files.createFile(path, PosixFilePermissions.asFileAttribute(ownerOnly));
		} else {
			final File file = Files.createFile(path).toFile();
			if (!(file.setReadable(false, false) && file.setReadable(true, true)
					&& file.setWritable(false, false) && file.setWritable(true, true))) {
				throw new IOException("Couldn't restrict the permissions of " + path);
			}
		}
	}

	private Path createUniqueKubernetesConfigFolder() {
		try {
			return Files.createTempDirectory(getProjectKubernetesConfigDir(), "config");
		} catch (IOException e) {
			throw new IllegalStateException("Temporary folder for kubectl config couldn't be created", e);
		}
	}

	// TODO: this code is duplicated from OpenShifts.getHomeDir
	// it should be revised together with token management
	// https://github.com/xtf-cz/xtf/issues/464
	private static String getHomeDir() {
		String home = System.getenv("HOME");
		if (home != null && !home.isEmpty()) {
			File f = new File(home);
			if (f.exists() && f.isDirectory()) {
				return home;
			}
		}
		return System.getProperty("user.home", ".");
	}

	private Path getProjectKubernetesConfigDir() {
		return Paths.get(KubernetesClientBinaryPathResolver.LOCAL_BINARY_CLIENT_TMP_DIR);
	}
}
