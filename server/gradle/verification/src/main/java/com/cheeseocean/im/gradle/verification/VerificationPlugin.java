package com.cheeseocean.im.gradle.verification;

import com.cheeseocean.im.gradle.verification.verify.BoundaryRule;
import com.cheeseocean.im.gradle.verification.verify.CodeConventionsTask;
import com.cheeseocean.im.gradle.verification.verify.ErrorHandlingGatesTask;
import com.cheeseocean.im.gradle.verification.verify.ModuleDependencyGraphTask;
import com.cheeseocean.im.gradle.verification.verify.PackageOwnershipTask;
import com.cheeseocean.im.gradle.verification.verify.SourcePatternBoundaryTask;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.artifacts.ProjectDependency;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFile;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.TaskProvider;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

public class VerificationPlugin implements Plugin<Project> {

    private static final String VERIFICATION_GROUP = "verification";

    private static final List<String> SERVICE_MAIN_PATHS = List.of(
            "/postdesk/src/main/java/",
            "/postbook/src/main/java/",
            "/postoffice/src/main/java/",
            "/postman/src/main/java/",
            "/postmaster/src/main/java/",
            "/postdepot/src/main/java/"
    );

    private static final List<String> FEATURE_MAIN_PATHS = List.of(
            "/postdesk/src/main/java/",
            "/postbook/src/main/java/",
            "/postoffice/src/main/java/",
            "/postman/src/main/java/",
            "/postmaster/src/main/java/",
            "/postdepot/src/main/java/",
            "/ops-cli/src/main/java/"
    );

    @Override
    public void apply(Project project) {
        TaskProvider<SourcePatternBoundaryTask> verifyHistory = registerHistoryBoundary(project);
        TaskProvider<SourcePatternBoundaryTask> verifyQueue = registerQueueBoundary(project);
        TaskProvider<SourcePatternBoundaryTask> verifyBusinessStorage = registerBusinessStorageBoundary(project);
        TaskProvider<SourcePatternBoundaryTask> verifyObjectStorage = registerObjectStorageBoundary(project);
        TaskProvider<SourcePatternBoundaryTask> verifyState = registerStateBoundary(project);
        TaskProvider<CodeConventionsTask> verifyConventions = registerCodeConventions(project);
        TaskProvider<ModuleDependencyGraphTask> verifyDependencyGraph = registerModuleDependencyGraph(project);
        TaskProvider<PackageOwnershipTask> verifyPackageOwnership = registerPackageOwnership(project);
        TaskProvider<ErrorHandlingGatesTask> verifyErrorHandling = registerErrorHandlingGates(project);

        TaskProvider<Task> verifyCompileGates = project.getTasks().register("verifyCompileGates", task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("聚合所有在 compileJava 阶段执行的架构边界、代码规范与错误处理门禁。");
            task.dependsOn(
                    verifyHistory,
                    verifyQueue,
                    verifyBusinessStorage,
                    verifyObjectStorage,
                    verifyState,
                    verifyConventions,
                    verifyErrorHandling
            );
        });

        project.getPlugins().withId("base", ignored ->
                project.getTasks().named("check").configure(task -> task.dependsOn(
                        verifyCompileGates,
                        verifyDependencyGraph,
                        verifyPackageOwnership
                ))
        );

        project.subprojects(sub -> sub.getPlugins().withId("java", ignored ->
                sub.getTasks().named("compileJava").configure(task -> task.dependsOn(verifyCompileGates))
        ));
    }

    private TaskProvider<SourcePatternBoundaryTask> registerHistoryBoundary(Project project) {
        return project.getTasks().register("verifyHistoryArchitectureBoundary", SourcePatternBoundaryTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("拒绝 history model/feature 泄漏 Mongo Document、BSON、JDBC 或形成存储适配器反向依赖。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-api/src/main/java",
                    "common/common-core/src/main/java",
                    "services/postdesk/src/main/java",
                    "services/postbook/src/main/java",
                    "services/postoffice/src/main/java",
                    "services/postman/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postdepot/src/main/java",
                    "runtime/ops-cli/src/main/java"
            ));
            task.getRules().set(List.of(
                    BoundaryRule.of(
                            "/common-api/src/main/java/",
                            "(?m)^\\s*import\\s+(org\\.springframework\\.data|org\\.jooq)\\.",
                            "common-api depends on persistence framework"
                    ),
                    BoundaryRule.of(
                            "/common-core/src/main/java/com/cheeseocean/im/common/core/history/model/",
                            "(?m)^\\s*import\\s+(org\\.springframework\\.data|org\\.bson|org\\.jooq)\\.",
                            "history model depends on persistence technology"
                    ),
                    BoundaryRule.of(
                            FEATURE_MAIN_PATHS,
                            "(?m)^\\s*import\\s+.*(storage\\.(jdbc|postgres)\\.|common\\.core\\.history\\.document|org\\.bson\\.|org\\.springframework\\.jdbc\\.|org\\.jooq\\.)",
                            "feature leaks history persistence type"
                    ),
                    BoundaryRule.of(
                            "/common-core/src/main/java/",
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.storage\\.(jdbc|postgres)\\.",
                            "common-core depends back on storage adapter"
                    )
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<SourcePatternBoundaryTask> registerQueueBoundary(Project project) {
        return project.getTasks().register("verifyQueueArchitectureBoundary", SourcePatternBoundaryTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("拒绝 common-core/feature 依赖 Kafka、Chronicle 或 infra-queue 实现。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-core/src",
                    "infra/infra-queue/src/main/java",
                    "services/postoffice/src/main/java",
                    "services/postman/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postbook/src/main/java"
            ));
            task.getRules().set(List.of(
                    BoundaryRule.of(
                            "/common-core/src/",
                            "(?m)^\\s*import\\s+(org\\.springframework\\.kafka|org\\.apache\\.kafka|net\\.openhft\\.chronicle|com\\.cheeseocean\\.im\\.infra\\.queue)\\.",
                            "common-core depends on queue implementation"
                    ),
                    BoundaryRule.of(
                            List.of(
                                    "/postoffice/src/main/java/",
                                    "/postman/src/main/java/",
                                    "/postmaster/src/main/java/",
                                    "/postbook/src/main/java/"
                            ),
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.infra\\.queue\\.",
                            "feature imports queue implementation"
                    ),
                    BoundaryRule.of(
                            "/infra-queue/src/main/java/",
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.(postoffice|postman|postmaster|postbook|postdesk|postdepot)\\.",
                            "infra-queue depends back on feature"
                    )
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<SourcePatternBoundaryTask> registerBusinessStorageBoundary(Project project) {
        return project.getTasks().register("verifyBusinessStorageArchitectureBoundary", SourcePatternBoundaryTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("拒绝 common-core/feature 泄漏 business 存储适配器（JDBC/PG）或原生驱动，防止反向依赖。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-core/src",
                    "infra/storage-jdbc/src/main/java",
                    "infra/storage-postgres/src/main/java",
                    "services/postdesk/src/main/java",
                    "services/postbook/src/main/java",
                    "services/postoffice/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postman/src/main/java",
                    "services/postdepot/src/main/java",
                    "runtime/ops-cli/src/main/java"
            ));
            task.getRules().set(List.of(
                    BoundaryRule.of(
                            "/common-core/src/",
                            "(?m)^\\s*import\\s+(org\\.springframework\\.data\\.mongodb|org\\.springframework\\.jdbc|org\\.jooq|com\\.mongodb|java\\.sql|javax\\.sql|com\\.zaxxer\\.hikari|org\\.postgresql|com\\.mysql)\\.",
                            "common-core depends on storage implementation or driver"
                    ),
                    BoundaryRule.of(
                            FEATURE_MAIN_PATHS,
                            "(?m)^\\s*import\\s+(com\\.cheeseocean\\.im\\.storage\\.(jdbc|postgres)|com\\.cheeseocean\\.im\\.common\\.core\\.business\\.mongo\\.(document|impl)|org\\.springframework\\.jdbc|org\\.jooq|com\\.zaxxer\\.hikari|org\\.postgresql|com\\.mysql)\\.",
                            "feature imports business persistence type"
                    ),
                    new BoundaryRule(
                            FEATURE_MAIN_PATHS,
                            List.of(
                                    "(?m)^\\s*import\\s+org\\.springframework\\.transaction\\.",
                                    "(?m)^\\s*@Transactional\\b"
                            ),
                            "feature bypasses PersistenceTransactionExecutor with Spring transaction API"
                    ),
                    BoundaryRule.of(
                            List.of("/storage-jdbc/src/main/java/", "/storage-postgres/src/main/java/"),
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.(postdesk|postbook|postdepot|postoffice|postmaster|postman|ops)\\.",
                            "storage adapter depends back on feature"
                    )
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<SourcePatternBoundaryTask> registerObjectStorageBoundary(Project project) {
        return project.getTasks().register("verifyObjectStorageArchitectureBoundary", SourcePatternBoundaryTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("拒绝 common-core/common-api/feature 依赖具体对象存储适配器或云厂商 SDK，防止反向依赖。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-core/src",
                    "common/common-api/src/main/java",
                    "infra/object-storage-local/src/main/java",
                    "infra/object-storage-s3/src/main/java",
                    "services/postdesk/src/main/java",
                    "services/postbook/src/main/java",
                    "services/postoffice/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postman/src/main/java",
                    "services/postdepot/src/main/java",
                    "runtime/ops-cli/src/main/java"
            ));
            String objectStorageImport = "(?m)^\\s*import\\s+(com\\.cheeseocean\\.im\\.objectstorage|software\\.amazon\\.awssdk|io\\.minio|com\\.aliyun\\.oss)\\.";
            task.getRules().set(List.of(
                    BoundaryRule.of(
                            List.of("/common-core/src/", "/common-api/src/main/java/"),
                            objectStorageImport,
                            "common module depends on object storage adapter or vendor SDK"
                    ),
                    BoundaryRule.of(
                            FEATURE_MAIN_PATHS,
                            objectStorageImport,
                            "feature imports object storage adapter or vendor SDK"
                    ),
                    BoundaryRule.of(
                            List.of("/object-storage-local/src/main/java/", "/object-storage-s3/src/main/java/"),
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.(postdesk|postbook|postdepot|postoffice|postmaster|postman|ops)\\.",
                            "object-storage adapter depends back on feature"
                    )
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<SourcePatternBoundaryTask> registerStateBoundary(Project project) {
        return project.getTasks().register("verifyStateArchitectureBoundary", SourcePatternBoundaryTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("拒绝 common-core 依赖 Redis 实现，或 feature 越过 state port 使用 adapter。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-core/src",
                    "infra/infra-state/src/main/java",
                    "services/postdesk/src/main/java",
                    "services/postbook/src/main/java",
                    "services/postdepot/src/main/java",
                    "services/postman/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postoffice/src/main/java"
            ));
            task.getRules().set(List.of(
                    new BoundaryRule(
                            List.of("/common-core/src/"),
                            List.of(
                                    "(?m)^\\s*import\\s+(org\\.springframework\\.data\\.redis|com\\.cheeseocean\\.im\\.infra\\.state)\\.",
                                    "(?m)^\\s*import\\s+.*\\.RedisCacheStore\\s*;"
                            ),
                            "common-core depends on state implementation"
                    ),
                    BoundaryRule.of(
                            SERVICE_MAIN_PATHS,
                            "(?m)^\\s*import\\s+(com\\.cheeseocean\\.im\\.common\\.core\\.store\\..*\\.redis|com\\.cheeseocean\\.im\\.infra\\.state)\\.",
                            "feature imports state adapter"
                    ),
                    BoundaryRule.of(
                            "/infra-state/src/main/java/",
                            "(?m)^\\s*import\\s+com\\.cheeseocean\\.im\\.(postdesk|postbook|postdepot|postman|postmaster|postoffice)\\.",
                            "infra-state depends back on feature"
                    )
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<CodeConventionsTask> registerCodeConventions(Project project) {
        return project.getTasks().register("verifyCodeConventions", CodeConventionsTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("校验 server 模块缩进格式、@Autowired、通配符 import、record 与日志规范。");
            task.getSourceFiles().from(allServerJavaSources(project));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<ModuleDependencyGraphTask> registerModuleDependencyGraph(Project project) {
        TaskProvider<ModuleDependencyGraphTask> provider = project.getTasks().register(
                "verifyModuleDependencyGraphBoundary",
                ModuleDependencyGraphTask.class,
                task -> {
                    task.setGroup(VERIFICATION_GROUP);
                    task.setDescription("从 Gradle 依赖图校验分层边界：feature 编译期不得直接依赖 infra/storage adapter，common/infra 不得反向依赖。");
                    task.getStampFile().set(stampFile(project, task.getName()));
                }
        );

        project.getGradle().projectsEvaluated(gradle -> {
            Map<String, Set<String>> compileDepsByModule = new LinkedHashMap<>();
            Map<String, Set<String>> runtimeDepsByModule = new LinkedHashMap<>();
            for (Project sub : project.getSubprojects()) {
                Set<String> compileDeps = new TreeSet<>();
                compileDeps.addAll(collectProjectDependencies(sub, "api"));
                compileDeps.addAll(collectProjectDependencies(sub, "implementation"));
                Set<String> runtimeOnlyDeps = collectProjectDependencies(sub, "runtimeOnly");
                compileDepsByModule.put(sub.getName(), compileDeps);
                runtimeDepsByModule.put(sub.getName(), runtimeOnlyDeps);
            }
            provider.configure(task -> {
                task.getCompileDependencies().set(compileDepsByModule);
                task.getRuntimeOnlyDependencies().set(runtimeDepsByModule);
            });
        });

        return provider;
    }

    private TaskProvider<PackageOwnershipTask> registerPackageOwnership(Project project) {
        Map<String, String> moduleRootPackages = new LinkedHashMap<>();
        moduleRootPackages.put("common/common-api", "com.cheeseocean.im.common.api");
        moduleRootPackages.put("common/common-core", "com.cheeseocean.im.common.core");
        moduleRootPackages.put("common/ops-api", "com.cheeseocean.im.common.ops");
        moduleRootPackages.put("infra/config", "com.cheeseocean.im.config");
        moduleRootPackages.put("infra/infra-queue", "com.cheeseocean.im.infra.queue");
        moduleRootPackages.put("infra/infra-state", "com.cheeseocean.im.infra.state");
        moduleRootPackages.put("infra/storage-jdbc", "com.cheeseocean.im.storage.jdbc");
        moduleRootPackages.put("infra/storage-postgres", "com.cheeseocean.im.storage.postgres");
        moduleRootPackages.put("infra/object-storage-local", "com.cheeseocean.im.objectstorage.local");
        moduleRootPackages.put("infra/object-storage-s3", "com.cheeseocean.im.objectstorage.s3");
        moduleRootPackages.put("infra/ops-agent", "com.cheeseocean.im.infra.ops");
        moduleRootPackages.put("runtime/bootstrap-all", "com.cheeseocean.im.bootstrap.all");
        moduleRootPackages.put("runtime/ops-cli", "com.cheeseocean.im.ops");
        moduleRootPackages.put("runtime/ops-center", "com.cheeseocean.im.opscenter");
        moduleRootPackages.put("services/postdesk", "com.cheeseocean.im.postdesk");
        moduleRootPackages.put("services/postbook", "com.cheeseocean.im.postbook");
        moduleRootPackages.put("services/postdepot", "com.cheeseocean.im.postdepot");
        moduleRootPackages.put("services/postman", "com.cheeseocean.im.postman");
        moduleRootPackages.put("services/postmaster", "com.cheeseocean.im.postmaster");
        moduleRootPackages.put("services/postoffice", "com.cheeseocean.im.postoffice");

        return project.getTasks().register("verifyPackageOwnershipBoundary", PackageOwnershipTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("校验所有子模块源码 package 前缀与模块所有权一致，消除 split-package。");
            task.getSourceFiles().from(allServerJavaSources(project));
            task.getModuleRootPackages().set(moduleRootPackages);
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private TaskProvider<ErrorHandlingGatesTask> registerErrorHandlingGates(Project project) {
        return project.getTasks().register("verifyErrorHandlingGates", ErrorHandlingGatesTask.class, task -> {
            task.setGroup(VERIFICATION_GROUP);
            task.setDescription("门禁检查：Gateway 禁止硬编码错误、Controller 禁止透传异常消息、日志禁止中文模板。");
            task.getSourceFiles().from(javaFilesIn(
                    project,
                    "common/common-api/src/main/java",
                    "common/common-core/src/main/java",
                    "common/ops-api/src/main/java",
                    "services/postdesk/src/main/java",
                    "services/postbook/src/main/java",
                    "services/postoffice/src/main/java",
                    "services/postman/src/main/java",
                    "services/postmaster/src/main/java",
                    "services/postdepot/src/main/java",
                    "infra/infra-queue/src/main/java",
                    "infra/infra-state/src/main/java",
                    "infra/ops-agent/src/main/java",
                    "runtime/ops-center/src/main/java",
                    "runtime/ops-cli/src/main/java"
            ));
            task.getStampFile().set(stampFile(project, task.getName()));
        });
    }

    private static ConfigurableFileCollection javaFilesIn(Project project, String... dirs) {
        ConfigurableFileCollection collection = project.files();
        for (String dir : dirs) {
            collection.from(project.fileTree(dir, tree -> tree.include("**/*.java")));
        }
        return collection;
    }

    private static Object allServerJavaSources(Project project) {
        return project.fileTree(project.getProjectDir(), tree -> {
            tree.include("**/src/main/java/**/*.java");
            tree.include("**/src/test/java/**/*.java");
            tree.exclude("**/build/**");
            tree.exclude("**/protocol/proto/**");
            tree.exclude("gradle/verification/**");
        });
    }

    private static Set<String> collectProjectDependencies(Project project, String configurationName) {
        Configuration configuration = project.getConfigurations().findByName(configurationName);
        if (configuration == null) {
            return Set.of();
        }
        Set<String> deps = new TreeSet<>();
        for (ProjectDependency dependency : configuration.getDependencies().withType(ProjectDependency.class)) {
            deps.add(dependency.getName());
        }
        return deps;
    }

    private static Provider<RegularFile> stampFile(Project project, String taskName) {
        return project.getLayout().getBuildDirectory().file("reports/verification/" + taskName + ".ok");
    }
}
