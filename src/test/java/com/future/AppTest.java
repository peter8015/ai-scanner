/*
 * AIscanner - Java source code scanner
 *
 * @author Peter Zhang
 * @date   April 25, 2026
 */
package com.future;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class AppTest {

    @Test
    void getGreetingShouldReturnMessage() {
        String greeting = App.getGreeting();
        assertNotNull(greeting);
        assertEquals("Hello from com.future!", greeting);
    }
}
