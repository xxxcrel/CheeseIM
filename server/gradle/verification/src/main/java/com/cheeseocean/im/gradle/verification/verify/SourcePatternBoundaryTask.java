package com.cheeseocean.im.gradle.verification.verify;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.ListProperty;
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
import java.util.regex.Pattern;

@CacheableTask
public abstract class SourcePatternBoundaryTask extends DefaultTask {

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    @Input
    public abstract ListProperty<BoundaryRule> getRules();

    @OutputFile
    public abstract RegularFileProperty getStampFile();

    @TaskAction
    public void verify() {
        List<CompiledRule> compiledRules = getRules().get().stream()
                .map(CompiledRule::compile)
                .toList();
        List<String> violations = new ArrayList<>();

        for (File source : VerificationSupport.sortedFiles(getSourceFiles().getFiles())) {
            String path = VerificationSupport.normalizedPath(source);
            String text = null;
            for (CompiledRule rule : compiledRules) {
                if (!rule.matchesPath(path)) {
                    continue;
                }
                if (text == null) {
                    text = VerificationSupport.readUtf8(source);
                }
                if (rule.matchesContent(text)) {
                    violations.add(rule.messagePrefix() + ": " + source);
                }
            }
        }

        VerificationSupport.finish(getStampFile().get().getAsFile().toPath(), violations);
    }

    private record CompiledRule(
            List<String> pathFragments,
            List<Pattern> patterns,
            String messagePrefix
    ) {
        static CompiledRule compile(BoundaryRule rule) {
            List<Pattern> compiledPatterns = rule.forbiddenRegexes().stream()
                    .map(Pattern::compile)
                    .toList();
            return new CompiledRule(rule.pathFragments(), compiledPatterns, rule.messagePrefix());
        }

        boolean matchesPath(String path) {
            for (String fragment : pathFragments) {
                if (path.contains(fragment)) {
                    return true;
                }
            }
            return false;
        }

        boolean matchesContent(String text) {
            for (Pattern pattern : patterns) {
                if (pattern.matcher(text).find()) {
                    return true;
                }
            }
            return false;
        }
    }
}
