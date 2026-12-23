package com.example.shortener.links;

import java.util.List;
import java.util.Set;

@FunctionalInterface
interface VisitStore {

    /**
     * @param handled the links whose visit needs no further attempt
     * @param stored how many links were updated
     * @param rejected how many visits came too late, because the link has stopped or is about to
     */
    record Result(Set<Long> handled, int stored, int rejected) {
    }

    /** Stores visits to different links. If it throws, none of them is stored. */
    Result store(List<Visit> visits);
}
