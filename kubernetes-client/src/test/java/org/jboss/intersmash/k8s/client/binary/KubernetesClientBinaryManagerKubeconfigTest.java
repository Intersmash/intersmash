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
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;

import org.jboss.intersmash.k8s.KubernetesConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import cz.xtf.core.config.XTFConfig;
import io.fabric8.kubernetes.api.model.Cluster;
import io.fabric8.kubernetes.api.model.Config;
import io.fabric8.kubernetes.api.model.NamedAuthInfo;
import io.fabric8.kubernetes.api.model.NamedContext;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;
import uk.org.webcompere.systemstubs.properties.SystemProperties;

/**
 * Verifies the kubeconfig written for kubectl when connecting with a token or a username and password: it honours the TLS
 * settings and is readable only by the current user, so that credentials are never passed as process arguments.
 */
@ExtendWith(SystemStubsExtension.class)
public class KubernetesClientBinaryManagerKubeconfigTest {

	private static final String URL = "https://192.0.2.1:8443";
	private static final String TOKEN = "not-a-real-token";

	@SystemStub
	private SystemProperties systemProperties;

	@TempDir
	Path tempDir;

	@AfterEach
	public void reloadConfig() {
		// system-stubs restores the properties after the test, but XTFConfig keeps its own copy
		System.clearProperty(KubernetesConfig.KUBERNETES_TLS_INSECURE);
		System.clearProperty(KubernetesConfig.KUBERNETES_CA_CERT_FILE);
		XTFConfig.loadConfig();
	}

	@Test
	public void kubeconfigVerifiesCertificateAgainstConfiguredCaTest() throws IOException {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		systemProperties.set(KubernetesConfig.KUBERNETES_CA_CERT_FILE, "/some/path/ca.pem");
		XTFConfig.loadConfig();

		final Config kubeconfig = write(TOKEN, null, null, "my-namespace");

		final Cluster cluster = kubeconfig.getClusters().get(0).getCluster();
		Assertions.assertEquals(URL, cluster.getServer());
		Assertions.assertEquals(Paths.get("/some/path/ca.pem").toAbsolutePath().toString(), cluster.getCertificateAuthority());
		Assertions.assertNotEquals(Boolean.TRUE, cluster.getInsecureSkipTlsVerify());

		final NamedAuthInfo user = kubeconfig.getUsers().get(0);
		Assertions.assertEquals(TOKEN, user.getUser().getToken());
		Assertions.assertNull(user.getUser().getPassword());

		Assertions.assertEquals(KubernetesClientBinaryManager.KUBECONFIG_NAME, kubeconfig.getCurrentContext());
		final NamedContext context = kubeconfig.getContexts().get(0);
		Assertions.assertEquals(kubeconfig.getCurrentContext(), context.getName());
		Assertions.assertEquals("my-namespace", context.getContext().getNamespace());
	}

	@Test
	public void kubeconfigUsesSystemTrustStoreWithoutCaTest() throws IOException {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		System.clearProperty(KubernetesConfig.KUBERNETES_CA_CERT_FILE);
		XTFConfig.loadConfig();

		final Cluster cluster = write(TOKEN, null, null, null).getClusters().get(0).getCluster();
		Assertions.assertNull(cluster.getCertificateAuthority());
		Assertions.assertNotEquals(Boolean.TRUE, cluster.getInsecureSkipTlsVerify());
	}

	@Test
	public void kubeconfigSkipsVerificationOnlyWhenTlsIsInsecureTest() throws IOException {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "true");
		systemProperties.set(KubernetesConfig.KUBERNETES_CA_CERT_FILE, "/some/path/ca.pem");
		XTFConfig.loadConfig();

		final Cluster cluster = write(TOKEN, null, null, null).getClusters().get(0).getCluster();
		Assertions.assertEquals(Boolean.TRUE, cluster.getInsecureSkipTlsVerify());
		Assertions.assertNull(cluster.getCertificateAuthority());
	}

	@Test
	public void kubeconfigCarriesUsernameAndPasswordTest() throws IOException {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		XTFConfig.loadConfig();

		final NamedAuthInfo user = write(null, "admin", "not-a-real-password", null).getUsers().get(0);
		Assertions.assertEquals("admin", user.getUser().getUsername());
		Assertions.assertEquals("not-a-real-password", user.getUser().getPassword());
		Assertions.assertNull(user.getUser().getToken());
	}

	@Test
	public void kubeconfigIsReadableOnlyByOwnerTest() throws IOException {
		Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
		final Path path = tempDir.resolve("kube.config");
		KubernetesClientBinaryManager.writeKubeconfig(path, URL, TOKEN, null, null, null);
		Assertions.assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path)));
	}

	private Config write(String token, String username, String password, String namespace) throws IOException {
		final Path path = tempDir.resolve("kube.config");
		KubernetesClientBinaryManager.writeKubeconfig(path, URL, token, username, password, namespace);
		return new KubernetesSerialization().unmarshal(new String(Files.readAllBytes(path), StandardCharsets.UTF_8),
				Config.class);
	}
}
