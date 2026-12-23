package com.example.shortener.links;

import java.util.List;

/**
 * What an operator sees of a link: its state, which blocks apply, and the link's own records, newest first.
 *
 * @param keyName the name of the API key that owns the link
 */
public record LinkBlocks(String code, String keyName, LinkState state, boolean linkBlocked, boolean keyBlocked,
        List<BlockRecord> records) {
}
