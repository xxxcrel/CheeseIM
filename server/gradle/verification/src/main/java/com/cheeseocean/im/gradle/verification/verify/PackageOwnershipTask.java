package com.cheeseocean.im.gradle.verification.verify;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CacheableTask
public abstract class PackageOwnershipTask extends DefaultTask {

    private static final Pattern PACKAGE_DECLARATION = Pattern.compile("(?m)^\\s*package\\s+([\\w.]+)\\s*;");

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    @Input
    public abstract MapProperty<String, String> getModuleRootPackages();

    @OutputFile
    public abstract RegularFileProperty getStampFile();

    @TaskAction
    public void verify() {
        Map<String, String> modulePackages = getModuleRootPackages().get();
        List<String> violations = new ArrayList<>();

        for (File source : VerificationSupport.sortedFiles(getSourceFiles().getFiles())) {
            String path = VerificationSupport.normalizedPath(source);
            Map.Entry<String, String> matchedEntry = findModule(modulePackages, path);
            if (matchedEntry == null) {
                continue;
            }
            String expectedPrefix = matchedEntry.getValue();
            Matcher matcher = PACKAGE_DECLARATION.matcher(VerificationSupport.readUtf8(source));
            if (!matcher.find()) {
                violations.add("missing package declaration: " + source);
                continue;
            }
            String actualPkg = matcher.group(1);
            if (!actualPkg.equals(expectedPrefix) && !actualPkg.startsWith(expectedPrefix + ".")) {
                violations.add(
                        "package ownership mismatch in " + matchedEntry.getKey()
                                + ": expected " + expectedPrefix + ".*, actual " + actualPkg
                                + " (" + source + ")"
                );
            }
        }

        VerificationSupport.finish(getStampFile().get().getAsFile().toPath(), violations);
    }

    private static Map.Entry<String, String> findModule(Map<String, String> modulePackages, String path) {
        for (Map.Entry<String, String> entry : modulePackages.entrySet()) {
            if (path.contains("/" + entry.getKey() + "/src/")) {
                return entry;
            }
        }
        return null;
    }
}
