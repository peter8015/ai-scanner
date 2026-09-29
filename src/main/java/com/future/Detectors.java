/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.reflect.code.CtCatch;
import spoon.reflect.code.CtCatchVariable;
import spoon.reflect.code.CtConstructorCall;
import spoon.reflect.code.CtInvocation;
import spoon.reflect.code.CtLiteral;
import spoon.reflect.code.CtLocalVariable;
import spoon.reflect.code.CtVariableAccess;
import spoon.reflect.declaration.CtClass;
import spoon.reflect.declaration.CtElement;
import spoon.reflect.declaration.CtField;
import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;
import spoon.reflect.visitor.filter.TypeFilter;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Rule detector collection: one static method per rule, lightweight detection
 * based on the Spoon AST. Detectors are stateless static methods for easy testing.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
final class Detectors {

    private Detectors() {
    }

    /** Closeable resource types (simplified list covering common resource classes). */
    private static final Set<String> RESOURCE_TYPES = Set.of(
            "java.io.InputStream", "java.io.OutputStream", "java.io.Reader", "java.io.Writer",
            "java.sql.Connection", "java.sql.Statement", "java.sql.PreparedStatement", "java.sql.ResultSet",
            "java.net.Socket", "java.net.ServerSocket", "java.nio.channels.Channel");

    private static final Set<String> SENSITIVE_WORDS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "apikey", "api_key",
            "accesskey", "access_key", "privatekey", "private_key", "credential");

    private static final Set<String> SPRING_STEREOTYPES = Set.of(
            "org.springframework.stereotype.Component",
            "org.springframework.stereotype.Service",
            "org.springframework.stereotype.Controller",
            "org.springframework.stereotype.Repository");

    private static final Set<String> NOT_THREAD_SAFE_TYPES = Set.of(
            "java.text.SimpleDateFormat", "java.util.Calendar", "java.util.GregorianCalendar",
            "java.util.HashMap", "java.util.ArrayList", "java.util.LinkedList",
            "java.util.HashSet", "java.text.DateFormat");

    private static final Set<String> WEAK_ALGORITHMS = Set.of("MD5", "SHA-1", "SHA1", "DES", "DESede", "ECB");

    /** R1: Resource leak — a Closeable variable is declared in a method without close() being called (try-with-resources excluded). */
    static void detectResourceLeak(CtType<?> type, List<Issue> issues) {
        for (CtMethod<?> method : type.getMethods()) {
            for (CtLocalVariable<?> var : method.getElements(new TypeFilter<>(CtLocalVariable.class))) {
                String varType = var.getType() == null ? "" : var.getType().getQualifiedName();
                if (!RESOURCE_TYPES.contains(varType)) {
                    continue;
                }
                // Whether var.close() is invoked anywhere in the method
                boolean closed = method.getElements(new TypeFilter<>(CtInvocation.class)).stream()
                        .anyMatch(inv -> "close".equals(inv.getExecutable().getSimpleName())
                                && inv.getTarget() instanceof CtVariableAccess<?> access
                                && var.getSimpleName().equals(access.getVariable().getSimpleName()));
                // Whether the declaration is a try-with-resources resource (in Spoon the resource
                // is not part of the regular statement flow)
                boolean inTryResource = var.getParent() != null
                        && var.getParent().getClass().getSimpleName().contains("CtTry");
                if (!closed && !inTryResource) {
                    issues.add(new Issue("R1", type, method,
                            "Resource " + varType.substring(varType.lastIndexOf('.') + 1)
                                    + " \"" + var.getSimpleName() + "\" is never closed (no close() call)",
                            var.getPosition() == null ? -1 : var.getPosition().getLine()));
                }
            }
        }
    }

    /** R2: Null pointer risk — a variable explicitly assigned null then invoked directly. */
    static void detectNullDereference(CtType<?> type, List<Issue> issues) {
        for (CtMethod<?> method : type.getMethods()) {
            method.getElements(new TypeFilter<>(CtInvocation.class)).forEach(inv -> {
                if (inv.getTarget() instanceof CtVariableAccess<?> access) {
                    String name = access.getVariable().getSimpleName();
                    // Simplified data flow: whether the variable is assigned a null literal in the method
                    boolean assignedNull = method.getElements(new TypeFilter<>(spoon.reflect.code.CtAssignment.class))
                            .stream()
                            .anyMatch(a -> a.getAssigned() instanceof CtVariableAccess<?> target
                                    && name.equals(target.getVariable().getSimpleName())
                                    && a.getAssignment() instanceof CtLiteral<?> lit && lit.getValue() == null);
                    if (assignedNull) {
                        issues.add(new Issue("R2", type, method,
                                "Variable \"" + name + "\" is assigned null and then invoked directly; NPE risk",
                                inv.getPosition() == null ? -1 : inv.getPosition().getLine()));
                    }
                }
            });
        }
    }

    /** R3: SQL injection — an SQL keyword appears inside string concatenation. */
    static void detectSqlInjection(CtType<?> type, List<Issue> issues) {
        for (CtMethod<?> method : type.getMethods()) {
            method.getElements(new TypeFilter<>(spoon.reflect.code.CtBinaryOperator.class)).forEach(op -> {
                String sqlLiteral = containsSqlKeyword(op);
                if (sqlLiteral != null && op.getKind() == spoon.reflect.code.BinaryOperatorKind.PLUS) {
                    issues.add(new Issue("R3", type, method,
                            "SQL statement built by string concatenation (keyword " + sqlLiteral
                                    + "); injection risk — prefer PreparedStatement parameter binding",
                            op.getPosition() == null ? -1 : op.getPosition().getLine()));
                }
            });
        }
    }

    private static String containsSqlKeyword(spoon.reflect.code.CtBinaryOperator<?> op) {
        for (spoon.reflect.code.CtExpression<?> operand : List.of(op.getLeftHandOperand(), op.getRightHandOperand())) {
            if (operand instanceof CtLiteral<?> lit && lit.getValue() instanceof String s) {
                String upper = s.toUpperCase(Locale.ROOT);
                for (String kw : List.of("SELECT ", "INSERT ", "UPDATE ", "DELETE ")) {
                    if (upper.contains(kw)) {
                        return kw.trim();
                    }
                }
            }
        }
        return null;
    }

    /** R4: Hardcoded credentials — a sensitively named variable/field assigned a non-empty string literal. */
    static void detectHardcodedCredentials(CtType<?> type, List<Issue> issues) {
        // Fields
        for (CtField<?> field : type.getFields()) {
            if (isSensitiveName(field.getSimpleName())
                    && field.getDefaultExpression() instanceof CtLiteral<?> lit
                    && lit.getValue() instanceof String s && !s.isEmpty()) {
                issues.add(new Issue("R4", type, null,
                        "Field \"" + field.getSimpleName() + "\" hardcodes a suspected credential",
                        field.getPosition() == null ? -1 : field.getPosition().getLine()));
            }
        }
        // Local variables
        for (CtMethod<?> method : type.getMethods()) {
            for (CtLocalVariable<?> var : method.getElements(new TypeFilter<>(CtLocalVariable.class))) {
                if (isSensitiveName(var.getSimpleName())
                        && var.getDefaultExpression() instanceof CtLiteral<?> lit
                        && lit.getValue() instanceof String s && !s.isEmpty()) {
                    issues.add(new Issue("R4", type, method,
                            "Local variable \"" + var.getSimpleName() + "\" hardcodes a suspected credential",
                            var.getPosition() == null ? -1 : var.getPosition().getLine()));
                }
            }
        }
    }

    private static boolean isSensitiveName(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return SENSITIVE_WORDS.stream().anyMatch(lower::contains);
    }

    /** R5: Empty catch block. */
    static void detectEmptyCatch(CtType<?> type, List<Issue> issues) {
        for (CtCatch catchBlock : type.getElements(new TypeFilter<>(CtCatch.class))) {
            if (catchBlock.getBody() == null || catchBlock.getBody().getStatements().isEmpty()) {
                CtCatchVariable<?> cv = catchBlock.getParameter();
                issues.add(new Issue("R5", type, null,
                        "Exception " + (cv == null ? "" : cv.getSimpleName())
                                + " is caught and silently ignored (empty catch block); at least log it",
                        catchBlock.getPosition() == null ? -1 : catchBlock.getPosition().getLine()));
            }
        }
    }

    /** R6: Unsafe deserialization. */
    static void detectUnsafeDeserialization(CtType<?> type, List<Issue> issues) {
        for (CtInvocation<?> inv : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            String sig = inv.getExecutable() == null ? "" : inv.getExecutable().getSignature();
            boolean objectRead = "readObject()".equals(sig)
                    && inv.getTarget() != null
                    && String.valueOf(inv.getTarget().getType()).contains("ObjectInputStream");
            boolean fastjson = inv.getExecutable() != null
                    && inv.getExecutable().getDeclaringType() != null
                    && String.valueOf(inv.getExecutable().getDeclaringType().getQualifiedName()).startsWith("com.alibaba.fastjson")
                    && List.of("parseObject", "parseArray", "parse").contains(inv.getExecutable().getSimpleName());
            if (objectRead || fastjson) {
                issues.add(new Issue("R6", type, null,
                        "Deserialization call " + sig + " without type whitelist validation; RCE risk",
                        inv.getPosition() == null ? -1 : inv.getPosition().getLine()));
            }
        }
    }

    /** R7: Weak cryptography / insecure randomness. */
    static void detectWeakCrypto(CtType<?> type, List<Issue> issues) {
        // Cipher/MessageDigest.getInstance("MD5" etc.)
        for (CtInvocation<?> inv : type.getElements(new TypeFilter<>(CtInvocation.class))) {
            if ("getInstance".equals(inv.getExecutable().getSimpleName())
                    && !inv.getArguments().isEmpty()
                    && inv.getArguments().get(0) instanceof CtLiteral<?> lit
                    && lit.getValue() instanceof String s
                    && WEAK_ALGORITHMS.contains(s.toUpperCase(Locale.ROOT))) {
                issues.add(new Issue("R7", type, null,
                        "Weak cryptographic algorithm \"" + s + "\"; prefer AES-GCM / SHA-256 or above",
                        inv.getPosition() == null ? -1 : inv.getPosition().getLine()));
            }
        }
        // new Random() / Math.random()
        for (CtConstructorCall<?> call : type.getElements(new TypeFilter<>(CtConstructorCall.class))) {
            if (call.getType() != null && "java.util.Random".equals(call.getType().getQualifiedName())) {
                issues.add(new Issue("R7", type, null,
                        "java.util.Random used for random numbers; use SecureRandom in security contexts",
                        call.getPosition() == null ? -1 : call.getPosition().getLine()));
            }
        }
    }

    /** R8: Path traversal — new File(concatenation) / Paths.get(concatenation). */
    static void detectPathTraversal(CtType<?> type, List<Issue> issues) {
        for (CtConstructorCall<?> call : type.getElements(new TypeFilter<>(CtConstructorCall.class))) {
            String t = call.getType() == null ? "" : call.getType().getQualifiedName();
            boolean fileApi = "java.io.File".equals(t) || "java.nio.file.Paths".equals(t);
            if (!fileApi) {
                continue;
            }
            boolean hasConcatArg = call.getArguments().stream()
                    .anyMatch(a -> a instanceof spoon.reflect.code.CtBinaryOperator<?> op
                            && op.getKind() == spoon.reflect.code.BinaryOperatorKind.PLUS);
            if (hasConcatArg) {
                issues.add(new Issue("R8", type, null,
                        "File path built by string concatenation (" + t.substring(t.lastIndexOf('.') + 1)
                                + "); path traversal risk when input is controllable — normalize and validate ../",
                        call.getPosition() == null ? -1 : call.getPosition().getLine()));
            }
        }
    }

    /** R9: Non-thread-safe instance fields in a Spring bean / singleton. */
    static void detectThreadSafety(CtType<?> type, List<Issue> issues) {
        boolean springBean = type.getAnnotations().stream()
                .anyMatch(a -> SPRING_STEREOTYPES.contains(a.getAnnotationType().getQualifiedName()));
        boolean singleton = springBean
                || (type instanceof CtClass<?> cls
                        && cls.getFields().stream().anyMatch(f ->
                                f.getType() != null && String.valueOf(f.getType()).contains(type.getSimpleName())
                                        && f.isStatic()));
        if (!singleton) {
            return;
        }
        for (CtField<?> field : type.getFields()) {
            String t = field.getType() == null ? "" : field.getType().getQualifiedName();
            if (NOT_THREAD_SAFE_TYPES.contains(t) && !field.isFinal() && !field.isStatic()) {
                issues.add(new Issue("R9", type, null,
                        "Mutable field \"" + field.getSimpleName() + "\" in a singleton/Spring bean has the "
                                + "non-thread-safe type " + t.substring(t.lastIndexOf('.') + 1)
                                + "; concurrency issues when shared across threads",
                        field.getPosition() == null ? -1 : field.getPosition().getLine()));
            }
        }
    }

    /** R10: SSRF — new URL(concatenation or variable) followed by openConnection/openStream. */
    static void detectSsrf(CtType<?> type, List<Issue> issues) {
        for (CtConstructorCall<?> call : type.getElements(new TypeFilter<>(CtConstructorCall.class))) {
            String t = call.getType() == null ? "" : call.getType().getQualifiedName();
            if (!"java.net.URL".equals(t)) {
                continue;
            }
            boolean concatArg = call.getArguments().stream()
                    .anyMatch(a -> a instanceof spoon.reflect.code.CtBinaryOperator<?> op
                            && op.getKind() == spoon.reflect.code.BinaryOperatorKind.PLUS);
            boolean paramArg = call.getArguments().stream()
                    .anyMatch(a -> a instanceof CtVariableAccess<?> va
                            && va.getVariable() != null
                            && va.getVariable().getSimpleName() != null);
            if (concatArg || paramArg) {
                issues.add(new Issue("R10", type, null,
                        "URL target comes from concatenation or external input without whitelist validation; "
                                + "SSRF risk — restrict to whitelist domains and block internal addresses",
                        call.getPosition() == null ? -1 : call.getPosition().getLine()));
            }
        }
    }
}
