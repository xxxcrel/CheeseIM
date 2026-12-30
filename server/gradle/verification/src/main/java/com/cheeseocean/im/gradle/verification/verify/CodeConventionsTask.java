package com.cheeseocean.im.gradle.verification.verify;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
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
public abstract class CodeConventionsTask extends DefaultTask {

    private static final Pattern TRAILING_WHITESPACE = Pattern.compile("(?m)[ \\t]+$");
    private static final Pattern WILDCARD_IMPORT = Pattern.compile("(?m)^\\s*import\\s+(static\\s+)?[^\\s;]+\\*\\s*;");
    private static final Pattern RESOURCE_OR_INJECT = Pattern.compile("(?m)^\\s*@(Resource|Inject)\\b");
    private static final Pattern AUTOWIRED_FIELD = Pattern.compile(
            "(?m)^\\s*@Autowired\\s*\\n\\s*(?:private|protected|public)\\s+[^({;\\n]+[;=]"
    );
    private static final Pattern SLF4J_ANNOTATION = Pattern.compile("(?m)^\\s*@Slf4j\\b");
    private static final Pattern SINGLE_LINE_EMPTY_RECORD = Pattern.compile(
            "(?m)^[ \\t]*(?:(?:public|private|protected)\\s+)?(?:static\\s+)?record\\s+\\w+[^{;\\n]*\\{[ \\t]*\\}[ \\t]*$"
    );

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    @OutputFile
    public abstract RegularFileProperty getStampFile();

    @TaskAction
    public void verify() {
        List<String> violations = new ArrayList<>();

        for (File source : VerificationSupport.sortedFiles(getSourceFiles().getFiles())) {
            String path = VerificationSupport.normalizedPath(source);
            String text = VerificationSupport.readUtf8(source);

            if (text.contains("\r\n")) {
                violations.add("CRLF line endings forbidden: " + source);
            }
            if (text.contains("\t")) {
                violations.add("Tab indentation forbidden: " + source);
            }
            if (TRAILING_WHITESPACE.matcher(text).find()) {
                violations.add("Trailing whitespace forbidden: " + source);
            }
            if (WILDCARD_IMPORT.matcher(text).find()) {
                violations.add("Wildcard import forbidden: " + source);
            }
            if (text.contains("@org.springframework.beans.factory.annotation.Autowired")) {
                violations.add("Fully-qualified @Autowired forbidden (import @Autowired instead): " + source);
            }
            if (RESOURCE_OR_INJECT.matcher(text).find()) {
                violations.add("Use constructor injection instead of @Resource/@Inject: " + source);
            }
            if (AUTOWIRED_FIELD.matcher(text).find()) {
                violations.add("@Autowired field injection forbidden (use constructor injection): " + source);
            }
            if (path.contains("/src/main/java/") && SLF4J_ANNOTATION.matcher(text).find()) {
                violations.add("Use CommonLoggers.<MODULE> instead of @Slf4j in src/main/java: " + source);
            }
            if (SINGLE_LINE_EMPTY_RECORD.matcher(text).find()) {
                violations.add("Use multi-line empty record body '{\\n}' instead of '{}': " + source);
            }
        }

        VerificationSupport.finish(getStampFile().get().getAsFile().toPath(), violations);
    }
}
