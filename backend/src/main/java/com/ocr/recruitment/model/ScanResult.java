package com.ocr.recruitment.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ScanResult {

    private boolean success;
    private String message;
    private String windowTitle;
    private int candidateCount;
    private List<CandidateCard> candidates;
    private long elapsedMs;
}
