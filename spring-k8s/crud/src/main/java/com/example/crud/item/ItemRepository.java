package com.example.crud.item;
import org.springframework.data.jpa.repository.*;
import java.util.List;
import java.util.Optional;
public interface ItemRepository extends JpaRepository<Item,Long>{
    List<Item> findByOwnerId(Long ownerId);
    Optional<Item>    findByIdAndOwnerId(Long id,Long ownerId);
}
