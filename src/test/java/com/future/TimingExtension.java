/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.extension.AfterTestExecutionCallback;
import org.junit.jupiter.api.extension.BeforeTestExecutionCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.ExtensionContext.Store;

/**
 * JUnit 5 test timing extension: records the start time of each test method
 * and prints the elapsed time (ms) when it finishes.
 *
 * <p>Usage (declarative registration in the test class):
 * <pre>
 *   &#064;RegisterExtension
 *   static final TimingExtension TIMING = new TimingExtension();
 * </pre>
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
public class TimingExtension implements BeforeTestExecutionCallback, AfterTestExecutionCallback {

    private static final Namespace NAMESPACE = Namespace.create(TimingExtension.class);
    private static final String START_KEY = "startNanos";

    @Override
    public void beforeTestExecution(ExtensionContext context) {
        getStore(context).put(START_KEY, System.nanoTime());
    }

    @Override
    public void afterTestExecution(ExtensionContext context) {
        Store store = getStore(context);
        Long startNanos = store.remove(START_KEY, Long.class);
        long elapsedMs = startNanos == null ? -1 : (System.nanoTime() - startNanos) / 1_000_000;
        System.out.println("[timing] " + displayName(context) + " took " + elapsedMs + " ms");
    }

    private Store getStore(ExtensionContext context) {
        return context.getStore(NAMESPACE);
    }

    private String displayName(ExtensionContext context) {
        return context.getRequiredTestClass().getSimpleName() + "#" + context.getRequiredTestMethod().getName();
    }
}
