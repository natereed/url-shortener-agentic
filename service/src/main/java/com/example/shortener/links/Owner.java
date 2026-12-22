package com.example.shortener.links;

/** The API key that owns links. The name is safe to log; the key itself is never kept. */
public record Owner(long id, String name) {
}
