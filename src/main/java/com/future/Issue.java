/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import spoon.reflect.declaration.CtMethod;
import spoon.reflect.declaration.CtType;

/**
 * A single code issue: rule ID, location (type/method/line), and description.
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class Issue {

    private final String ruleId;
    private final String typeName;
    private final String methodName;
    private final int line;
    private final String message;

    public Issue(String ruleId, CtType<?> type, CtMethod<?> method, String message, int line) {
        this.ruleId = ruleId;
        this.typeName = type.getQualifiedName();
        this.methodName = method == null ? null : method.getSimpleName();
        this.line = line;
        this.message = message;
    }

    public String getRuleId() {
        return ruleId;
    }

    public String getTypeName() {
        return typeName;
    }

    public String getMethodName() {
        return methodName;
    }

    public int getLine() {
        return line;
    }

    public String getMessage() {
        return message;
    }
}
