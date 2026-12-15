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
package org.jboss.intersmash.k8s;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import cz.xtf.core.config.XTFConfig;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;
import uk.org.webcompere.systemstubs.properties.SystemProperties;

@ExtendWith(SystemStubsExtension.class)
public class KubernetesConfigTlsTest {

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
	public void tlsVerificationIsSkippedByDefaultTest() {
		System.clearProperty(KubernetesConfig.KUBERNETES_TLS_INSECURE);
		XTFConfig.loadConfig();
		Assertions.assertEquals(KubernetesConfig.DEFAULT_KUBERNETES_TLS_INSECURE, KubernetesConfig.isTlsInsecure());
		// until the default is flipped in the next release
		Assertions.assertTrue(KubernetesConfig.isTlsInsecure());
	}

	@Test
	public void tlsVerificationIsSkippedWhenExplicitlyRequestedTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "true");
		XTFConfig.loadConfig();
		Assertions.assertTrue(KubernetesConfig.isTlsInsecure());
	}

	@Test
	public void tlsVerificationIsEnabledWhenExplicitlyRequestedTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_TLS_INSECURE, "false");
		XTFConfig.loadConfig();
		Assertions.assertFalse(KubernetesConfig.isTlsInsecure());
	}

	@Test
	public void caCertFileIsNotSetByDefaultTest() {
		System.clearProperty(KubernetesConfig.KUBERNETES_CA_CERT_FILE);
		XTFConfig.loadConfig();
		Assertions.assertNull(KubernetesConfig.caCertFile());
	}

	@Test
	public void caCertFileIsReadFromConfigurationTest() {
		systemProperties.set(KubernetesConfig.KUBERNETES_CA_CERT_FILE, "/some/path/ca.pem");
		XTFConfig.loadConfig();
		Assertions.assertEquals("/some/path/ca.pem", KubernetesConfig.caCertFile());
	}
}
