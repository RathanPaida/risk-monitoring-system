package com.rathan.riskmonitor.transaction.dto;

public class BulkTransactionResponse {
    private int ingestedCount;
    private int alertsGenerated;
    private int duplicatesSkipped;

    public BulkTransactionResponse() {
    }

    public BulkTransactionResponse(int ingestedCount, int alertsGenerated) {
        this(ingestedCount, alertsGenerated, 0);
    }

    public BulkTransactionResponse(int ingestedCount, int alertsGenerated, int duplicatesSkipped) {
        this.ingestedCount = ingestedCount;
        this.alertsGenerated = alertsGenerated;
        this.duplicatesSkipped = duplicatesSkipped;
    }

    public int getIngestedCount() {
        return ingestedCount;
    }

    public void setIngestedCount(int ingestedCount) {
        this.ingestedCount = ingestedCount;
    }

    public int getAlertsGenerated() {
        return alertsGenerated;
    }

    public void setAlertsGenerated(int alertsGenerated) {
        this.alertsGenerated = alertsGenerated;
    }

    public int getDuplicatesSkipped() {
        return duplicatesSkipped;
    }

    public void setDuplicatesSkipped(int duplicatesSkipped) {
        this.duplicatesSkipped = duplicatesSkipped;
    }
}
