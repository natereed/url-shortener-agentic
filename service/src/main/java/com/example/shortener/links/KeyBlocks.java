package com.example.shortener.links;

import java.util.List;

/** What an operator sees of an API key: whether it is blocked, and its records, newest first. */
public record KeyBlocks(String name, boolean blocked, List<BlockRecord> records) {
}
