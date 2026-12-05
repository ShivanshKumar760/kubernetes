package com.example.crud.auth;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;


public final class AuthDtos {
    private AuthDtos() {}

    public static class RegisterRequest{
        @Email @NotBlank
        private String email;
        @NotBlank  @Size(min=6)
        private String password;

        public RegisterRequest() {}

        public String getEmail() {return email;}
        public void setEmail(String email) {this.email=email;}
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password=password;}

    }

    public static class LoginRequest{
        @NotBlank 
        private String email;
        @NotBlank 
        private String password;

        public LoginRequest() {}

        public String getEmail() { return email; }
        public void setEmail(String email) { this.email=email;}
        public String getPassword(){ return password; }
        public void setPassword(String password){this.password=password;}
    }

    public static class UserResponse{
        private final Long id;
        private final String email;

        public UserResponse(Long id,String email){
            this.id=id;
            this.email=email;
        }

        public Long getId() {return id;}
        public String getEmail() { return email; }
    }

    public static class TokenResponse{
        private final String token;

        public TokenResponse(String token) {this.token=token;}

        public String getToken() { return token; }
    }
}
