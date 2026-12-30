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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@CacheableTask
public abstract class ErrorHandlingGatesTask extends DefaultTask {

    private static final Pattern SERVER_ENVELOPE_ERROR = Pattern.compile("\\bServerEnvelope\\.error\\s*\\(");
    private static final Pattern LINE_COMMENT = Pattern.compile("//.*$");
    private static final Pattern GET_MESSAGE_CALL = Pattern.compile("\\b\\w+\\.getMessage\\s*\\(\\s*\\)");
    private static final Pattern LOG_TEMPLATE = Pattern.compile(
            "\\blog\\.(?:trace|debug|info|warn|error)\\s*\\(\\s*\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\""
    );
    private static final Pattern CHINESE_CHAR = Pattern.compile("[\\u4e00-\\u9fff]");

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

            // 1. Gateway 禁止在 GatewayErrorMapper 之外直接调用 ServerEnvelope.error(...)
            if (path.contains("/services/postoffice/src/main/java/")
                    && !path.endsWith("/GatewayErrorMapper.java")
                    && SERVER_ENVELOPE_ERROR.matcher(text).find()) {
                violations.add("Gateway hardcodes ServerEnvelope.error outside GatewayErrorMapper: " + source);
            }

            // 2. Controller / Advice / Filter / Interceptor / Mapper 禁止直接透传异常 getMessage()
            if (isWebEdgeSource(path)) {
                String[] lines = text.split("\\R", -1);
                for (int i = 0; i < lines.length; i++) {
                    String codeOnly = LINE_COMMENT.matcher(lines[i]).replaceAll("");
                    if (GET_MESSAGE_CALL.matcher(codeOnly).find()) {
                        violations.add("Web edge leaks exception.getMessage(): " + source + ":" + (i + 1));
                    }
                }
            }

            // 3. 生产日志语句禁止包含中文字符（允许 JavaDoc 与注释中的中文）
            Matcher logMatcher = LOG_TEMPLATE.matcher(text);
            while (logMatcher.find()) {
                String template = logMatcher.group(1);
                if (CHINESE_CHAR.matcher(template).find()) {
                    violations.add("Chinese log template in production code (" + template + "): " + source);
                }
            }
        }

        VerificationSupport.finish(getStampFile().get().getAsFile().toPath(), violations);
    }

    private static boolean isWebEdgeSource(String path) {
        if (!path.contains("/services/postdesk/src/main/java/")
                && !path.contains("/runtime/ops-center/src/main/java/")) {
            return false;
        }
        return path.contains("/controller/")
                || path.contains("/exception/")
                || path.contains("/filter/")
                || path.contains("/interceptor/")
                || path.endsWith("OpsCenterExceptionHandler.java")
                || path.endsWith("OpsErrorMapper.java");
    }
}
