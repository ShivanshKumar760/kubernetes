package com.example.crud.auth;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

@Service 
public class JwtService {
    private final JwtEncoder encoder;
    private final long expiryMinutes;

    public JwtService(JwtEncoder encoder,@Value ("${app.jwt.expiry-minutes}") long expiryMinutes){
        this.encoder=encoder;
        this.expiryMinutes=expiryMinutes;
    }

    public String createToken(Long userId,String email){
        Instant now=Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                            .subject(String.valueOf(userId))
                            .claim("email",email)
                            .issuedAt(now)
                            .expiresAt(now.plus(expiryMinutes,ChronoUnit.MINUTES))
                            .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header,claims)).getTokenValue();
    }
}
