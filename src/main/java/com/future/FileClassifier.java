/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.reflect.declaration.CtEnum;
import spoon.reflect.declaration.CtInterface;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Classifies parsed types by layered architecture conventions.
 *
 * <p>Three classification dimensions:
 * <ol>
 *   <li><b>Architecture layer</b> — by package name and type name conventions:
 *       controller / service / repository / config / dto / model / exception / util /
 *       application (entry point) / other</li>
 *   <li><b>Type kind</b> — class / interface / enum / record / annotation</li>
 *   <li><b>Test code</b> — located in the test source set (package contains "test"
 *       or class name ends with Test/Tests/IT)</li>
 * </ol>
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class FileClassifier {

    /** Architecture layer enum. */
    public enum Layer {
        CONTROLLER("controller"), SERVICE("service"), REPOSITORY("repository"),
        CONFIG("config"), DTO("dto"), MODEL("model"), EXCEPTION("exception"),
        UTIL("util"), APPLICATION("application"), OTHER("other");

        private final String label;

        Layer(String label) {
            this.label = label;
        }

        public String getLabel() {
            return label;
        }
    }

    /**
     * Groups types by architecture layer, returned as layer -> types (stable order).
     */
    public Map<Layer, List<CtType<?>>> classifyByLayer(List<CtType<?>> types) {
        Map<Layer, List<CtType<?>>> result = new LinkedHashMap<>();
        for (Layer layer : Layer.values()) {
            result.put(layer, new ArrayList<>());
        }
        for (CtType<?> type : types) {
            result.get(layerOf(type)).add(type);
        }
        return result;
    }

    /**
     * Determines the layer of a type: package name suffix first, then class name suffix.
     */
    public Layer layerOf(CtType<?> type) {
        String pkg = type.getPackage() == null ? "" : type.getPackage().getQualifiedName().toLowerCase();
        String simpleName = type.getSimpleName().toLowerCase();

        if (pkg.endsWith("controller") || pkg.contains(".web") || simpleName.endsWith("controller")) {
            return Layer.CONTROLLER;
        }
        if (pkg.endsWith("service") || simpleName.endsWith("service")) {
            return Layer.SERVICE;
        }
        if (pkg.endsWith("repository") || pkg.endsWith("dao") || simpleName.endsWith("repository")) {
            return Layer.REPOSITORY;
        }
        if (pkg.endsWith("config") || pkg.contains(".configuration") || simpleName.endsWith("config")) {
            return Layer.CONFIG;
        }
        if (pkg.endsWith("dto") || pkg.endsWith("request") || pkg.endsWith("response")
                || simpleName.endsWith("dto") || simpleName.endsWith("request") || simpleName.endsWith("response")) {
            return Layer.DTO;
        }
        if (pkg.endsWith("model") || pkg.endsWith("domain") || pkg.endsWith("entity")) {
            return Layer.MODEL;
        }
        if (pkg.endsWith("exception") || simpleName.endsWith("exception")) {
            return Layer.EXCEPTION;
        }
        if (pkg.endsWith("util") || pkg.endsWith("utils") || simpleName.endsWith("util") || simpleName.endsWith("utils")) {
            return Layer.UTIL;
        }
        if (hasMainMethod(type)) {
            return Layer.APPLICATION;
        }
        return Layer.OTHER;
    }

    /**
     * Type kind label: record detection is based on the superclass,
     * annotation on CtAnnotationType.
     */
    public String kindOf(CtType<?> type) {
        if (type instanceof CtEnum) {
            return "enum";
        }
        if (type instanceof CtInterface) {
            return "interface";
        }
        if (type.getSuperclass() != null && "java.lang.Record".equals(type.getSuperclass().getQualifiedName())) {
            return "record";
        }
        if (type.getClass().getSimpleName().startsWith("CtAnnotationType")) {
            return "annotation";
        }
        return "class";
    }

    /**
     * Whether the type is test code: package contains a "test" segment,
     * or the class name ends with Test/Tests/IT/ITCase.
     */
    public boolean isTestCode(CtType<?> type) {
        String pkg = type.getPackage() == null ? "" : type.getPackage().getQualifiedName().toLowerCase();
        String name = type.getSimpleName();
        return pkg.contains(".test") || pkg.startsWith("test.")
                || name.endsWith("Test") || name.endsWith("Tests")
                || name.endsWith("IT") || name.endsWith("ITCase");
    }

    /**
     * Prints the full classification report.
     */
    public void printClassificationReport(List<CtType<?>> types) {
        System.out.println("==== File Classification Report ====");

        System.out.println("-- By Architecture Layer --");
        Map<Layer, List<CtType<?>>> byLayer = classifyByLayer(types);
        for (Map.Entry<Layer, List<CtType<?>>> entry : byLayer.entrySet()) {
            if (entry.getValue().isEmpty()) {
                continue;
            }
            List<String> names = entry.getValue().stream().map(CtType::getSimpleName).toList();
            System.out.println(entry.getKey().getLabel() + " (" + entry.getValue().size() + "): " + names);
        }

        System.out.println("-- By Type Kind --");
        Map<String, List<String>> byKind = new LinkedHashMap<>();
        for (CtType<?> type : types) {
            byKind.computeIfAbsent(kindOf(type), k -> new ArrayList<>()).add(type.getSimpleName());
        }
        byKind.forEach((kind, names) -> System.out.println(kind + " (" + names.size() + "): " + names));

        List<String> testTypes = types.stream().filter(this::isTestCode).map(CtType::getSimpleName).toList();
        System.out.println("-- Test Code --");
        System.out.println("Test-related types " + testTypes.size() + ": " + testTypes);
    }

    private static boolean hasMainMethod(CtType<?> type) {
        return type.getMethods().stream()
                .anyMatch(m -> "main".equals(m.getSimpleName())
                        && m.getParameters().size() == 1
                        && String.valueOf(m.getParameters().get(0).getType()).contains("String[]"));
    }
}
