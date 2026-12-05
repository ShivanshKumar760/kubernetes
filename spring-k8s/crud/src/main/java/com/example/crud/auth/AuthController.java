package com.example.crud.auth;
import com.example.crud.user.User;
import com.example.crud.auth.AuthDtos.*;
import com.example.crud.user.UserRepository;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/auth")
public class AuthController {
    private final UserRepository users;
    private final PasswordEncoder encoder;
    private final JwtService jwt;

    public AuthController(UserRepository users,PasswordEncoder encoder,JwtService jwt){
        this.users=users;
        this.encoder=encoder;
        this.jwt=jwt;
    }
    
    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid  @RequestBody RegisterRequest req){
        if(users.existsByEmail(req.getEmail())){
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error","Email already exist"));
        }
        User saved=users.save(new User(req.getEmail(),encoder.encode(req.getPassword())));
        return ResponseEntity.status(HttpStatus.CREATED).body(new UserResponse(saved.getId(),saved.getEmail()));

    }
    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest req) {
        return users.findByEmail(req.getEmail())
                .filter(u -> encoder.matches(req.getPassword(), u.getPassword()))
                .<ResponseEntity<?>>map(u -> ResponseEntity.ok(new TokenResponse(jwt.createToken(u.getId(), u.getEmail()))))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Bad credentials")));
    }
}
