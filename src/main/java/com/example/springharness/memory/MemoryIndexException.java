package com.example.springharness.memory;

/** The SQLite record was committed, but its semantic index could not be updated. */
public class MemoryIndexException extends IllegalStateException {
    public MemoryIndexException(String message, Throwable cause) {
        super(message, cause);
    }
}
