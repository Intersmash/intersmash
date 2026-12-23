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
package org.jboss.intersmash.k8s.client;

import org.jboss.intersmash.k8s.KubernetesConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import cz.xtf.core.config.XTFConfig;
import io.fabric8.kubernetes.client.Config;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;
import uk.org.webcompere.systemstubs.properties.SystemProperties;

/**
 * Verifies that the fabric8 client used with a token or a username and password honours the TLS settings.
 */
@ExtendWith(SystemStubsExtension.class)
public class KubernetesTlsTest {

	@SystemStub
	private SystemProperties systemProperties;

	@AfterEach
	public void reloadConfig() {
		// system-stubs restores the properties after the test, but XTFConfig keeps its own copy
		System.clearProperty(KubernetesConfig.KUBERNETES_TLS_INSECURE);
		System.clearProperty(KubernetesConfig.KUBERNETES_CA_CERT_FILE);
		XTFConfig.loadConfig();
	}

	@Test
	public void certificatesAreTrustedWhenTlsIsInsecureTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "true");
		systemProperties.set(KubernetesConfig.KUBERNETES_CA_CERT_FILE, "/some/path/ca.pem");
		XTFConfig.loadConfig();

		final Config config = Config.empty();
		Kubernetes.setupTls(config);

		Assertions.assertTrue(config.isTrustCerts());
	}

	@Test
	public void certificateIsVerifiedAgainstConfiguredCaTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		systemProperties.set(KubernetesConfig.KUBERNETES_CA_CERT_FILE, "/some/path/ca.pem");
		XTFConfig.loadConfig();

		final Config config = Config.empty();
		config.setTrustCerts(true);
		Kubernetes.setupTls(config);

		Assertions.assertFalse(config.isTrustCerts());
		Assertions.assertEquals("/some/path/ca.pem", config.getCaCertFile());
	}

	@Test
	public void certificateIsVerifiedAgainstDefaultTrustStoreWithoutCaTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		System.clearProperty(KubernetesConfig.KUBERNETES_CA_CERT_FILE);
		XTFConfig.loadConfig();

		final Config config = Config.empty();
		Kubernetes.setupTls(config);

		Assertions.assertFalse(config.isTrustCerts());
		Assertions.assertNull(config.getCaCertFile());
	}
}
