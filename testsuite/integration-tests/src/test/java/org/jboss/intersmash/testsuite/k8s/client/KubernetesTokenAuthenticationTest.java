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
package org.jboss.intersmash.testsuite.k8s.client;

import org.apache.commons.lang3.StringUtils;
import org.jboss.intersmash.k8s.KubernetesConfig;
import org.jboss.intersmash.k8s.client.Kuberneteses;
import org.jboss.intersmash.k8s.client.binary.KubernetesClientBinary;
import org.jboss.intersmash.testsuite.junit5.categories.KubernetesTest;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Verifies that both Kubernetes clients can connect with a token, while verifying the API server certificate against the
 * configured CA, i.e. {@code intersmash.kubernetes.tls.insecure=false} and {@code intersmash.kubernetes.ca.cert.file}.
 * <p>
 * The test is skipped unless a master token is configured, so that it does not affect runs that rely on a kubeconfig. The CI
 * workflow runs it twice: with the right CA (it must pass) and with a wrong one (it must fail with a TLS error).
 */
@KubernetesTest
public class KubernetesTokenAuthenticationTest {

	@BeforeAll
	static void checkConfiguration() {
		Assumptions.assumeTrue(StringUtils.isNotEmpty(KubernetesConfig.masterToken()),
				"No Kubernetes master token configured, skipping");
		Assertions.assertFalse(KubernetesConfig.isTlsInsecure(),
				"TLS verification must be enabled: set " + KubernetesConfig.KUBERNETES_TLS_INSECURE + "=false");
		Assertions.assertTrue(StringUtils.isNotEmpty(KubernetesConfig.caCertFile()),
				"A CA certificate must be configured: set " + KubernetesConfig.KUBERNETES_CA_CERT_FILE);
	}

	@Test
	void fabric8ClientConnectsWithTokenAndVerifiedTlsTest() {
		Assertions.assertFalse(Kuberneteses.master().namespaces().list().getItems().isEmpty());
	}

	@Test
	void binaryClientConnectsWithTokenAndVerifiedTlsTest() {
		final KubernetesClientBinary binary = Kuberneteses.masterBinary();
		final String output = binary.execute("get", "namespaces");
		Assertions.assertNotNull(output, "kubectl failed, check the log for the reason");
		Assertions.assertTrue(output.contains("kube-system"));
	}
}
