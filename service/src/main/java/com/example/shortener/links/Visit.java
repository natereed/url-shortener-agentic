package com.example.shortener.links;

import java.time.Instant;

/** The latest visit to a link with idle expiry. It says nothing about the visitor. */
record Visit(long linkId, Instant visitedAt) {
}
