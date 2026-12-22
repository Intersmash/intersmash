/*
 * Copyright (C) 2023 Red Hat, Inc.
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
package org.jboss.intersmash.provision.helm.wildfly;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.jboss.intersmash.application.openshift.helm.WildflyHelmChartOpenShiftApplication;
import org.jboss.intersmash.provision.helm.HelmChartOpenShiftProvisioner;
import org.jboss.intersmash.provision.openshift.WaitersUtil;
import org.jboss.intersmash.util.openshift.WildflyOpenShiftUtils;
import org.slf4j.event.Level;

import cz.xtf.core.image.Image;
import cz.xtf.core.openshift.OpenShifts;
import cz.xtf.core.waiting.WaiterException;
import cz.xtf.core.waiting.failfast.FailFastCheck;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.openshift.api.model.Build;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

/**
 * An OpenShift provisioner that can provision WildFly applications through Wildfly Helm Charts.
 */
@Slf4j
public class WildflyHelmChartOpenShiftProvisioner extends HelmChartOpenShiftProvisioner<WildflyHelmChartOpenShiftApplication> {

	private static final String RUNTIME_IMAGE_STREAM_TAG = "latest";
	private static final String BUILDER_IMAGE_STREAM_TAG = "latest";
	private static final Set<String> FAILED_BUILD_PHASES = Set.of("Failed", "Error", "Cancelled");
	private static final int BUILD_LOG_TAIL_LINES = 50;

	/**
	 * Time the current deployment started, used to ignore builds left over from previous runs.
	 */
	private Instant deployStart = Instant.EPOCH;

	public WildflyHelmChartOpenShiftProvisioner(@NonNull WildflyHelmChartOpenShiftApplication application) {
		super(application);
	}

	@Override
	public void preDeploy() {
		super.preDeploy();
		WildflyOpenShiftUtils.createImageStream(this.getApplication().getBuilderImage(), computeBuilderImageStreamName(),
				BUILDER_IMAGE_STREAM_TAG);
		WildflyOpenShiftUtils.createImageStream(this.getApplication().getRuntimeImage(), computeRuntimeImageStreamName(),
				RUNTIME_IMAGE_STREAM_TAG);
	}

	private String computeBuilderImageStreamName() {
		return String.format("wildfly-openshift-%s", this.getApplication().getName());
	}

	private String computeRuntimeImageStreamName() {
		return String.format("wildfly-runtime-openshift-%s", this.getApplication().getName());
	}

	@Override
	public void postUndeploy() {
		OpenShifts.master().deleteImageStream(
				Image.from(this.getApplication().getRuntimeImage()).getImageStream(computeRuntimeImageStreamName(),
						RUNTIME_IMAGE_STREAM_TAG));
		OpenShifts.master().deleteImageStream(
				Image.from(this.getApplication().getBuilderImage()).getImageStream(computeBuilderImageStreamName(),
						BUILDER_IMAGE_STREAM_TAG));
		super.postUndeploy();
	}

	@Override
	public void deploy() {
		// small margin to tolerate second-precision k8s timestamps and local/cluster clock skew
		deployStart = Instant.now().minusSeconds(30);
		ffCheck = new S2iBuildFailFastCheck();
		super.deploy();
	}

	@Override
	protected void waitForReplicas(int replicas) {
		try {
			super.waitForReplicas(replicas);
			WaitersUtil.serviceEndpointsAreReady(openShift, getApplication().getName(), replicas, 8080)
					.level(Level.DEBUG)
					.waitFor();
			if (replicas > 0) {
				WaitersUtil.routeIsUp(getUrl(application.getName(), false))
						.level(Level.DEBUG)
						.waitFor();
			}
		} catch (WaiterException e) {
			logDiagnostics();
			throw e;
		}
	}

	/**
	 * Returns the builds created by the release BuildConfigs (i.e. {@code <app>-build-artifacts} and {@code <app>})
	 * since the current deployment started.
	 */
	private List<Build> getReleaseBuilds() {
		final String appName = getApplication().getName();
		final Set<String> buildConfigNames = Set.of(appName, appName + "-build-artifacts");
		return openShift.getBuilds().stream()
				.filter(b -> b.getStatus() != null && b.getStatus().getConfig() != null
						&& buildConfigNames.contains(b.getStatus().getConfig().getName()))
				.filter(b -> !parseTimestamp(b.getMetadata().getCreationTimestamp()).isBefore(deployStart))
				.sorted(Comparator.comparing(b -> b.getMetadata().getName()))
				.collect(Collectors.toList());
	}

	private static boolean isFailed(Build build) {
		return build.getStatus() != null && FAILED_BUILD_PHASES.contains(build.getStatus().getPhase());
	}

	private static String describe(Build build) {
		return String.format("%s %s: %s - %s",
				build.getMetadata().getName(),
				build.getStatus().getPhase(),
				build.getStatus().getReason(),
				build.getStatus().getMessage());
	}

	private static Instant parseTimestamp(String timestamp) {
		if (timestamp == null) {
			return Instant.EPOCH;
		}
		try {
			return Instant.parse(timestamp);
		} catch (DateTimeParseException e) {
			return Instant.EPOCH;
		}
	}

	/**
	 * Fails the replicas wait as soon as one of the release S2I builds ends up in a failed phase.
	 * Image pull errors are not considered, since the WildFly Helm Charts deployment reports {@code ErrImagePull}
	 * by design until the build completes.
	 */
	private class S2iBuildFailFastCheck implements FailFastCheck {
		private String reason = "reason not specified";

		@Override
		public boolean hasFailed() {
			try {
				Optional<Build> failed = getReleaseBuilds().stream()
						.filter(WildflyHelmChartOpenShiftProvisioner::isFailed)
						.findFirst();
				failed.ifPresent(b -> reason = "S2I build " + describe(b));
				return failed.isPresent();
			} catch (RuntimeException e) {
				log.debug("Unable to check S2I builds status for {}", getApplication().getName(), e);
				return false;
			}
		}

		@Override
		public String reason() {
			return reason;
		}
	}

	/**
	 * Logs builds, build logs, pods and events related to the release, to help diagnosing a failed deployment.
	 * This method never throws.
	 */
	private void logDiagnostics() {
		final String appName = getApplication().getName();
		log.warn("Deployment of {} failed, collecting diagnostics...", appName);
		try {
			List<Build> builds = getReleaseBuilds();
			if (builds.isEmpty()) {
				log.warn("No S2I builds found for {}", appName);
			}
			for (Build build : builds) {
				log.warn("Build {} (started: {}, completed: {})", describe(build),
						build.getStatus().getStartTimestamp(), build.getStatus().getCompletionTimestamp());
				if (isFailed(build)) {
					try {
						List<String> lines = Arrays.asList(
								Objects.toString(openShift.getBuildLog(build), "").split("\\R"));
						String tail = String.join(System.lineSeparator(),
								lines.subList(Math.max(0, lines.size() - BUILD_LOG_TAIL_LINES), lines.size()));
						log.warn("Last {} lines of build {} log:{}{}", BUILD_LOG_TAIL_LINES,
								build.getMetadata().getName(), System.lineSeparator(), tail);
					} catch (RuntimeException e) {
						log.warn("Unable to retrieve log of build {}: {}", build.getMetadata().getName(), e.getMessage());
					}
				}
			}
		} catch (RuntimeException e) {
			log.warn("Unable to retrieve builds for {}: {}", appName, e.getMessage());
		}
		try {
			for (Pod pod : getPods()) {
				String containers = pod.getStatus().getContainerStatuses().stream()
						.map(WildflyHelmChartOpenShiftProvisioner::describe)
						.collect(Collectors.joining(", "));
				log.warn("Pod {} phase: {}, containers: [{}]", pod.getMetadata().getName(), pod.getStatus().getPhase(),
						containers);
			}
		} catch (RuntimeException e) {
			log.warn("Unable to retrieve pods for {}: {}", appName, e.getMessage());
		}
		try {
			List<Event> events = openShift.getEvents().stream()
					.filter(e -> e.getInvolvedObject() != null && e.getInvolvedObject().getName() != null
							&& e.getInvolvedObject().getName().startsWith(appName))
					.filter(e -> !parseTimestamp(eventTimestamp(e)).isBefore(deployStart))
					.sorted(Comparator.comparing(e -> parseTimestamp(eventTimestamp(e))))
					.collect(Collectors.toList());
			for (Event event : events) {
				log.warn("Event {} {} {} {}/{}: {}", eventTimestamp(event), event.getType(), event.getReason(),
						event.getInvolvedObject().getKind(), event.getInvolvedObject().getName(), event.getMessage());
			}
		} catch (RuntimeException e) {
			log.warn("Unable to retrieve events for {}: {}", appName, e.getMessage());
		}
	}

	private static String describe(ContainerStatus status) {
		String state = "unknown";
		if (status.getState() != null) {
			if (status.getState().getWaiting() != null) {
				state = "waiting (" + status.getState().getWaiting().getReason() + ": "
						+ status.getState().getWaiting().getMessage() + ")";
			} else if (status.getState().getTerminated() != null) {
				state = "terminated (" + status.getState().getTerminated().getReason() + ")";
			} else if (status.getState().getRunning() != null) {
				state = "running";
			}
		}
		return String.format("%s ready=%s restarts=%s %s", status.getName(), status.getReady(),
				status.getRestartCount(), state);
	}

	private static String eventTimestamp(Event event) {
		if (event.getLastTimestamp() != null) {
			return event.getLastTimestamp();
		}
		if (event.getEventTime() != null) {
			return event.getEventTime().getTime();
		}
		return event.getMetadata() != null ? event.getMetadata().getCreationTimestamp() : null;
	}
}
