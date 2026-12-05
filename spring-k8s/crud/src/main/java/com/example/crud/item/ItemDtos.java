package com.example.crud.item;
import jakarta.validation.constraints.*;
import java.time.Instant;
public final class ItemDtos {
    private ItemDtos() {}

    //Request Body of POST /items and PUT /items/{id}. Jackson needs the no-arg constructor + setters
    public static class ItemRequest{
        @NotBlank 
        private String title;
        private String description;
        public ItemRequest() {}

        public String getTitle() {return title;}
        public void setTitle(String title){this.title=title;}
        public String getDescription() {return description;}
        public void setDescription(String description){ this.description=description;}

    }

    // What the API returns. Jackson writes it using the getters.
    public static class ItemResponse{
        private final Long id;
        private final String title;
        private final String description;
        private final Instant createdAt;
        private final Instant updatedAt;

        public ItemResponse(Long id , String title , String description , Instant createdAt , Instant updatedAt){
            this.id=id;
            this.title=title;
            this.description=description;
            this.createdAt=createdAt;
            this.updatedAt=updatedAt;
        }

        static ItemResponse from(Item i){
            return new ItemResponse(i.getId(), i.getTitle(), i.getDescription(), i.getCreatedAt(), i.getUpdatedAt());
        }

        public Long getId() { return id; }
        public String getTitle() { return title; }
        public String getDescription() { return description; }
        public Instant getCreatedAt() { return createdAt; }
        public Instant getUpdatedAt() { return updatedAt; }
    }
}
