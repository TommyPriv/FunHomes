package de.funsmp.funhomes;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HomeNameTest {
    private boolean valid(String name) { return name.matches("[a-z0-9_-]{1,24}"); }
    @Test void acceptsSupportedNames() {
        assertTrue(valid("default")); assertTrue(valid("base_2")); assertTrue(valid("nether-home"));
    }
    @Test void rejectsInvalidNames() {
        assertFalse(valid("")); assertFalse(valid("A-home")); assertFalse(valid("two words"));
        assertFalse(valid("this-home-name-is-far-too-long"));
    }
}
