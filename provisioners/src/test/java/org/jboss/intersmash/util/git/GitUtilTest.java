/*
 * Copyright (C) 2026 Red Hat, Inc.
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
package org.jboss.intersmash.util.git;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class GitUtilTest {

	@TempDir
	Path tempDir;

	@Test
	public void testCloneRepositoryWithBranchAndCommitSha() throws IOException {
		Path originDir = tempDir.resolve("origin");
		GitProject origin = GitUtil.initRepository(originDir);

		Path testFile = originDir.resolve("test.txt");
		Files.writeString(testFile, "initial content");
		origin.add(testFile);
		origin.commit("Initial commit");

		String firstCommitSha = origin.getRevHash();
		Assertions.assertThat(firstCommitSha).isNotNull();

		Files.writeString(testFile, "second content");
		origin.add(testFile);
		origin.commit("Second commit");

		String secondCommitSha = origin.getRevHash();
		Assertions.assertThat(secondCommitSha).isNotNull().isNotEqualTo(firstCommitSha);

		String repoUrl = originDir.toAbsolutePath().toString();
		String branchName;
		try (org.eclipse.jgit.api.Git g = org.eclipse.jgit.api.Git.open(originDir.toFile())) {
			branchName = g.getRepository().getBranch();
		}

		// Clone by branch
		Path cloneDir1 = tempDir.resolve("clone1");
		GitProject clone1 = GitUtil.cloneRepository(cloneDir1, repoUrl, branchName);
		Assertions.assertThat(clone1.getRevHash()).isEqualToIgnoringCase(secondCommitSha);

		// Clone by branch with matching expectedSha
		Path cloneDir2 = tempDir.resolve("clone2");
		GitProject clone2 = GitUtil.cloneRepositoryAndVerify(cloneDir2, repoUrl, branchName, secondCommitSha);
		Assertions.assertThat(clone2.getRevHash()).isEqualToIgnoringCase(secondCommitSha);

		// Clone by branch with mismatching expectedSha should fail assertion
		Path cloneDir3 = tempDir.resolve("clone3");
		Assertions.assertThatThrownBy(() -> GitUtil.cloneRepositoryAndVerify(cloneDir3, repoUrl, branchName, firstCommitSha))
				.isInstanceOf(AssertionError.class)
				.hasMessageContaining("HEAD commit SHA does not match expected commit SHA");

		// Clone and checkout specific commit SHA
		Path cloneDir4 = tempDir.resolve("clone4");
		GitProject clone4 = GitUtil.cloneRepository(cloneDir4, repoUrl, firstCommitSha);
		Assertions.assertThat(clone4.getRevHash()).isEqualToIgnoringCase(firstCommitSha);
	}
}
