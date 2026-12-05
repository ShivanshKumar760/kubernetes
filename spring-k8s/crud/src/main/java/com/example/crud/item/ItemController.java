package com.example.crud.item;
import com.example.crud.item.ItemDtos.ItemRequest;
import com.example.crud.item.ItemDtos.ItemResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/items")
public class ItemController {
    private final ItemRepository items;
    public ItemController(ItemRepository items){
        this.items=items;
    }

    private static Long userId(Jwt jwt){
        return Long.valueOf(jwt.getSubject());
    }

    @PostMapping 
    public ResponseEntity<ItemResponse> create(@AuthenticationPrincipal Jwt jwt,@Valid  @RequestBody  ItemRequest req){
        Item saved = items.save(new Item(req.getTitle(),req.getDescription(),userId(jwt)));
        return ResponseEntity.status(HttpStatus.CREATED).body(ItemResponse.from(saved));

    }

    @GetMapping
    public List<ItemResponse> list(@AuthenticationPrincipal Jwt jwt){
        return items.findByOwnerId(userId(jwt)).stream().map(ItemResponse::from).toList();
    }

    @GetMapping("/{id}")
    public ResponseEntity<ItemResponse> get(@AuthenticationPrincipal Jwt jwt,@PathVariable Long id) {
        return items.findByIdAndOwnerId(id, userId(jwt)).map(i->ResponseEntity.ok(ItemResponse.from(i))).orElse(ResponseEntity.notFound().build());
    }
    
    @PutMapping("/{id}")
    public ResponseEntity<ItemResponse> update(@AuthenticationPrincipal Jwt jwt,@PathVariable Long id,@Valid @RequestBody  ItemRequest req){
        return items.findByIdAndOwnerId(id,userId(jwt))
        .map(i->{
            i.setTitle(req.getTitle());
            i.setDescription(req.getDescription());
            return ResponseEntity.ok(ItemResponse.from(items.save(i)));
        }).orElse(ResponseEntity.notFound().build());
    }
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return items.findByIdAndOwnerId(id, userId(jwt)).map(i -> {
            items.delete(i);
            return ResponseEntity.noContent().<Void>build();
        }).orElse(ResponseEntity.notFound().build());
    }

}
