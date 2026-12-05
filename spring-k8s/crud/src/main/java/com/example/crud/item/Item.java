package com.example.crud.item;
import jakarta.persistence.*;
import java.time.Instant;

@Entity 
@Table(name="items")
public class Item {
    @Id 
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String title;

    private String description;

    @Column(name="owner_id",nullable = false)
    private Long ownerId;

    @Column(nullable = false,updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected Item() {}

    public Item(String title,String description,Long ownerId){
        this.title=title;
        this.description=description;
        this.ownerId=ownerId;
    }

    @PrePersist 
    void onCreate(){createdAt=updatedAt=Instant.now();}

    @PreUpdate 
    void onUpdate() {updatedAt=Instant.now();}

    public Long getId() { return id;}
    public String getTitle() { return title;}
    public String getDescription() { return description;}
    public Long getOwnerId() { return ownerId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setTitle(String title) { this.title = title; }
    public void setDescription(String description) { this.description = description; }
}
