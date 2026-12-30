package com.cheeseocean.im.gradle.verification.verify;

import java.io.Serializable;
import java.util.List;

public record BoundaryRule(
        List<String> pathFragments,
        List<String> forbiddenRegexes,
        String messagePrefix
) implements Serializable {

    public BoundaryRule {
        pathFragments = List.copyOf(pathFragments);
        forbiddenRegexes = List.copyOf(forbiddenRegexes);
    }

    public static BoundaryRule of(List<String> pathFragments, String forbiddenRegex, String messagePrefix) {
        return new BoundaryRule(pathFragments, List.of(forbiddenRegex), messagePrefix);
    }

    public static BoundaryRule of(String pathFragment, String forbiddenRegex, String messagePrefix) {
        return new BoundaryRule(List.of(pathFragment), List.of(forbiddenRegex), messagePrefix);
    }
}
