package com.paystream.recon.matching;

import java.util.List;

/**
 * @param resolutions new ones only (not those earlier runs recorded)
 * @param matched bank records where everyone agrees
 * @param awaiting our operations whose day, or the day after it, has no file yet (P9-8)
 */
public record MatchResult(
        List<Finding> findings, List<Resolution> resolutions, int matched, int awaiting) {}
