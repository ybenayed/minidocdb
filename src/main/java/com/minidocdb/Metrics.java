package com.minidocdb;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Compteurs de lecture, pour mesurer ce que lit réellement la base.
 * Les valeurs (lignes / octets) sont reproductibles, contrairement au temps.
 */
public class Metrics {
    private final AtomicLong linesRead = new AtomicLong();
    private final AtomicLong bytesRead = new AtomicLong();
    private final AtomicLong docsParsed = new AtomicLong();

    public void addLine(long bytes) {
        linesRead.incrementAndGet();
        bytesRead.addAndGet(bytes);
    }

    public void addParsed() {
        docsParsed.incrementAndGet();
    }

    public long linesRead() { return linesRead.get(); }
    public long bytesRead() { return bytesRead.get(); }
    public long docsParsed() { return docsParsed.get(); }

    public void reset() {
        linesRead.set(0);
        bytesRead.set(0);
        docsParsed.set(0);
    }

    @Override
    public String toString() {
        return "lignes=" + linesRead() + ", octets=" + bytesRead() + ", docsParsés=" + docsParsed();
    }
}