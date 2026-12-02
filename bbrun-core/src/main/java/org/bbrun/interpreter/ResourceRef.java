package org.bbrun.interpreter;

/**
 * The value of a resource's name in a script ({@code shopApi}): it can be held in a variable or
 * passed to a function, and a method called on it ({@code api.post(...)}) goes to that resource.
 *
 * @param name the configured resource's name
 */
public record ResourceRef(String name) {

    @Override
    public String toString() {
        return name;
    }
}
