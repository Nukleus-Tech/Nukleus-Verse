package com.nukleus.vrmeeting.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.springframework.stereotype.Component;

import java.security.Key;
import java.util.Date;

@Component
public class JwtUtil {


    private final String SECRET_KEY =
            "nukleus-vr-meeting-secret-key-2026-admin-auth";


    private final long EXPIRATION_TIME =
            1000 * 60 * 60 * 24; // 24 hours



    private Key configuredAdminKey;

    @org.springframework.beans.factory.annotation.Value("${nukleus.admin.jwt.key:}")
    void configureAdminKey(String encoded) {
        if (encoded.isBlank()) return;
        final byte[] bytes;
        try {
            bytes = java.util.Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalStateException("Invalid admin JWT signing key encoding");
        }
        if (bytes.length < 32 || java.security.MessageDigest.isEqual(bytes,
                SECRET_KEY.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            throw new IllegalStateException("A distinct admin JWT signing key of at least 32 bytes is required");
        }
        configuredAdminKey = Keys.hmacShaKeyFor(bytes);
    }

    public boolean hasExternalSigningKey() {
        return configuredAdminKey != null;
    }

    private Key getSigningKey() {
        if (configuredAdminKey != null) return configuredAdminKey;

        return Keys.hmacShaKeyFor(
                SECRET_KEY.getBytes()
        );
    }



    public String generateToken(String email) {


        return Jwts.builder()

                .setSubject(email)

                .setIssuedAt(
                        new Date()
                )

                .setExpiration(
                        new Date(
                                System.currentTimeMillis()
                                +
                                EXPIRATION_TIME
                        )
                )

                .signWith(
                        getSigningKey(),
                        SignatureAlgorithm.HS256
                )

                .compact();
    }



    public String extractEmail(String token) {


        return Jwts.parserBuilder()

                .setSigningKey(
                        getSigningKey()
                )

                .build()

                .parseClaimsJws(token)

                .getBody()

                .getSubject();
    }



    public boolean validateToken(String token) {

        try {

            Jwts.parserBuilder()

                    .setSigningKey(
                            getSigningKey()
                    )

                    .build()

                    .parseClaimsJws(token);


            return true;


        } catch(Exception e) {

            return false;
        }
    }
}