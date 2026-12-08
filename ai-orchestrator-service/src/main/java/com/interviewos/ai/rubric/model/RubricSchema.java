package com.interviewos.ai.rubric.model;

public enum RubricSchema {
    CODING,
    BEHAVIORAL,
    RESUME_BASED,
    SYSTEM_DESIGN,
    // QB-59: dedicated rubric schemas for Agentic & Incident tracks
    AGENTIC_ENGINEERING,
    SYSTEM_TROUBLESHOOTING;

    public static RubricSchema fromTrack(String track) {
        if (track == null || track.isBlank()) {
            return CODING;
        }
        String upper = track.toUpperCase();
        // QB-59: route AGENTIC and INCIDENT/TROUBLESHOOT tracks before CODING fallback
        if (upper.contains("AGENTIC")) {
            return AGENTIC_ENGINEERING;
        }
        if (upper.contains("INCIDENT") || upper.contains("TROUBLESHOOT")) {
            return SYSTEM_TROUBLESHOOTING;
        }
        if (upper.contains("BEHAVIORAL") || upper.contains("LEADERSHIP")) {
            return BEHAVIORAL;
        }
        if (upper.contains("RESUME")) {
            return RESUME_BASED;
        }
        if (upper.contains("SYSTEM_DESIGN") || upper.contains("ARCHITECTURE") || upper.contains("HLD")) {
            return SYSTEM_DESIGN;
        }
        return CODING;
    }
}
