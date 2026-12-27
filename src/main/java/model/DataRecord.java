package model;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;

@JsonPropertyOrder({"id", "category", "amount", "score", "active", "timestamp", "region", "tax", "notes", "departmentId"})
public class DataRecord {
    public long id;
    public String category;
    public double amount;
    public int score;
    public boolean active;
    public long timestamp;
    public String region;
    public double tax;
    public String notes;
    public int departmentId;

    public DataRecord() {}

    public DataRecord(long id, String category, double amount, int score, boolean active,
                      long timestamp, String region, double tax, String notes, int departmentId) {
        this.id = id;
        this.category = category;
        this.amount = amount;
        this.score = score;
        this.active = active;
        this.timestamp = timestamp;
        this.region = region;
        this.tax = tax;
        this.notes = notes;
        this.departmentId = departmentId;
    }
}