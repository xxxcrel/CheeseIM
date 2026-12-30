package com.cheeseocean.im.gradle.verification.verify;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

@CacheableTask
public abstract class ModuleDependencyGraphTask extends DefaultTask {

    private static final Set<String> ADAPTER_PROJECTS = Set.of(
            "infra-queue",
            "infra-state",
            "storage-jdbc",
            "storage-postgres",
            "object-storage-local",
            "object-storage-s3",
            "ops-agent"
    );

    private static final Set<String> SERVICE_PROJECTS = Set.of(
            "postdesk",
            "postbook",
            "postdepot",
            "postoffice",
            "postman",
            "postmaster"
    );

    private static final Set<String> RUNTIME_PROJECTS = Set.of(
            "bootstrap-all",
            "ops-cli",
            "ops-center"
    );

    @Input
    public abstract MapProperty<String, Set<String>> getCompileDependencies();

    @Input
    public abstract MapProperty<String, Set<String>> getRuntimeOnlyDependencies();

    @OutputFile
    public abstract RegularFileProperty getStampFile();

    @TaskAction
    public void verify() {
        Map<String, Set<String>> compileMap = new TreeMap<>(getCompileDependencies().get());
        Map<String, Set<String>> runtimeMap = getRuntimeOnlyDependencies().get();
        List<String> violations = new ArrayList<>();

        for (Map.Entry<String, Set<String>> entry : compileMap.entrySet()) {
            String name = entry.getKey();
            Set<String> compileDeps = entry.getValue();
            Set<String> allDeps = new LinkedHashSet<>(compileDeps);
            allDeps.addAll(runtimeMap.getOrDefault(name, Set.of()));

            if ("common-api".equals(name) && !allDeps.isEmpty()) {
                violations.add("common-api must not depend on other subprojects: " + allDeps);
            }
            if ("common-core".equals(name)) {
                List<String> forbidden = allDeps.stream()
                        .filter(dep -> !"common-api".equals(dep))
                        .toList();
                if (!forbidden.isEmpty()) {
                    violations.add("common-core must only depend on common-api: " + forbidden);
                }
            }
            if (ADAPTER_PROJECTS.contains(name)) {
                List<String> forbidden = allDeps.stream()
                        .filter(dep -> SERVICE_PROJECTS.contains(dep) || RUNTIME_PROJECTS.contains(dep))
                        .toList();
                if (!forbidden.isEmpty()) {
                    violations.add("adapter " + name + " must not depend on service/runtime modules: " + forbidden);
                }
                if ("storage-jdbc".equals(name) && allDeps.contains("storage-postgres")) {
                    violations.add("storage-jdbc must remain dialect agnostic: [storage-postgres]");
                }
            }
            if (SERVICE_PROJECTS.contains(name)) {
                List<String> forbiddenCompile = compileDeps.stream()
                        .filter(dep -> ADAPTER_PROJECTS.contains(dep) || RUNTIME_PROJECTS.contains(dep))
                        .toList();
                if (!forbiddenCompile.isEmpty()) {
                    violations.add(
                            "service " + name
                                    + " compile classpath must not depend on adapters/runtime (use runtimeOnly for adapters): "
                                    + forbiddenCompile
                    );
                }
                List<String> forbiddenCrossService = allDeps.stream()
                        .filter(dep -> SERVICE_PROJECTS.contains(dep) && !name.equals(dep))
                        .toList();
                if (!forbiddenCrossService.isEmpty()) {
                    violations.add("service " + name + " must not depend directly on other service modules: " + forbiddenCrossService);
                }
            }
        }

        VerificationSupport.finish(getStampFile().get().getAsFile().toPath(), violations);
    }
}
