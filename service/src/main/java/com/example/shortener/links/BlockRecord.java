package com.example.shortener.links;

import java.time.Instant;

/**
 * One successful block or unblock.
 *
 * @param changed false if the target already was as the operator wanted it
 */
public record BlockRecord(Action action, String operatorName, String reason, Instant recordedAt, boolean changed) {

    public enum Action { BLOCK, UNBLOCK }
}
