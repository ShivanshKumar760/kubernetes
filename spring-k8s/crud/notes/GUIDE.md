# Spring Boot CRUD (JWT + JPA/Hibernate + PostgreSQL) → Docker → Kompose → Kubernetes (k3s on DigitalOcean): Ingress first, then Gateway API, then Helm

A compact end-to-end guide, same shape as the Node.js one. Order: **build app → containerize → learn K8s → build cluster → convert with Kompose → deploy behind an Ingress with Let's Encrypt → understand Ingress vs Gateway API → migrate to a Gateway → package everything as a Helm chart → debug.**

The same app and the same Service are exposed three ways: with an **Ingress** (§7), with a **Gateway API** `Gateway` + `HTTPRoute` (§9), and with a **Helm chart** that can do either (§10). A free **Let's Encrypt** certificate is requested and renewed automatically by cert-manager in all of them (§10.7 explains exactly *how the certificate gets created* when the chart uses an Ingress). **Secrets are never written to a file or pushed to GitHub**: they are created with `kubectl create secret`.

| Section | What you get |
|---|---|
| §1–§5 | The app, Docker, how Kubernetes works, the cluster |
| **§6 Kompose** | Turn a `docker-compose.yml` into Kubernetes YAML, what it does well and what it gets wrong |
| **§7 Deploy with an Ingress** | Plain YAML + Traefik Ingress + HTTPS |
| **§8 Ingress vs Gateway API** | The differences, side by side |
| **§9 Migrate to Gateway API** | Run both, test on a temporary hostname, cut over, clean up, roll back |
| **§10 Helm** | A chart with `values.yaml`, an `ingress`/`gateway`/`none` switch, certificate flow, upgrade and rollback |
| §11–§13 | `kubectl` essentials and debugging, next steps, what was and was not tested |

> **What differs from the Node.js version** (everything else is the same idea):
> - The app is a **JVM** app: a multi-stage Docker build, slower start (so a `startupProbe`), more memory (256–512 Mi, not 128).
> - The database is **PostgreSQL** (a StatefulSet), not MongoDB. The app reaches it through a JDBC URL.
> - Health checks use **Spring Boot Actuator** (`/actuator/health/liveness` and `/readiness`).
> - JWT uses **Spring Security's resource server** (Nimbus JOSE under the hood), with an HMAC secret, not a hand-written middleware.

---

## 1. The Spring Boot CRUD app (Spring Security + JWT + JPA/Hibernate + PostgreSQL)

**Versions used here:** Spring Boot **4.2.x** (4.2.0 is what start.spring.io generated for you; the code was written against the 4.1 line and uses only stable APIs), Java **21**, Hibernate 7.x, Spring Security 7.x, PostgreSQL **17**. Generate a fresh skeleton at <https://start.spring.io> if you want the newest patch; the code below only uses stable APIs.

> **Spring Boot 4 renamed the starters** (it is now modular). The web starter is **`spring-boot-starter-webmvc`** (not `-web`), and test starters are `spring-boot-starter-<x>-test`. If you copy a pom from a Boot 3 tutorial, this is the first thing that breaks.

```
app/
├── Dockerfile
├── .dockerignore
├── pom.xml
└── src/main/
    ├── java/com/example/crud/
    │   ├── CrudApplication.java
    │   ├── config/SecurityConfig.java
    │   ├── auth/{AuthController.java,JwtService.java,AuthDtos.java}
    │   ├── user/{User.java,UserRepository.java}
    │   └── item/{Item.java,ItemRepository.java,ItemController.java,ItemDtos.java}
    └── resources/application.yml
```

```bash
mkdir -p app/src/main/java/com/example/crud/{config,auth,user,item} app/src/main/resources && cd app
```

**pom.xml**
```xml
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
  <modelVersion>4.0.0</modelVersion>

  <parent>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-parent</artifactId>
    <version>4.2.0</version>          <!-- whatever start.spring.io / VS Code gave you -->
    <relativePath/>
  </parent>

  <groupId>com.example</groupId>
  <artifactId>crud</artifactId>
  <version>1.0</version>

  <properties>
    <java.version>21</java.version>
  </properties>

  <dependencies>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-webmvc</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-data-jpa</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-security</artifactId>
    </dependency>
    <dependency>
      <!-- brings Spring Security's JWT support (Nimbus); used here to SIGN and VERIFY tokens.
           In Boot 4 the artifact is called ...-security-oauth2-resource-server -->
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-security-oauth2-resource-server</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-validation</artifactId>
    </dependency>
    <dependency>
      <groupId>org.springframework.boot</groupId>
      <artifactId>spring-boot-starter-actuator</artifactId>
    </dependency>
    <dependency>
      <groupId>org.postgresql</groupId>
      <artifactId>postgresql</artifactId>
      <scope>runtime</scope>
    </dependency>
  </dependencies>

  <build>
    <plugins>
      <plugin>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-maven-plugin</artifactId>
      </plugin>
    </plugins>
  </build>
</project>
```

**src/main/resources/application.yml**
```yaml
spring:
  application:
    name: crud
  datasource:
    url: ${SPRING_DATASOURCE_URL:jdbc:postgresql://localhost:5432/crudapp}
    username: ${SPRING_DATASOURCE_USERNAME:crud}
    password: ${SPRING_DATASOURCE_PASSWORD:crud}
  jpa:
    open-in-view: false
    hibernate:
      ddl-auto: update          # creates/updates tables for learning. For real systems use Flyway/Liquibase + "validate" (§12)

app:
  jwt:
    secret: ${JWT_SECRET}       # no default on purpose: the app refuses to start without it
    expiry-minutes: 60

management:
  endpoint:
    health:
      probes:
        enabled: true           # /actuator/health/liveness and /actuator/health/readiness
  endpoints:
    web:
      exposure:
        include: health

server:
  shutdown: graceful            # finish in-flight requests when K8s stops the pod
```

> **Relaxed binding.** Spring Boot maps environment variables to properties, so `SPRING_DATASOURCE_URL` sets `spring.datasource.url`. That is how Kubernetes will configure the app without changing the image. `JWT_SECRET` is read through the `${JWT_SECRET}` placeholder above.

**CrudApplication.java**
```java
package com.example.crud;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class CrudApplication {
    public static void main(String[] args) {
        SpringApplication.run(CrudApplication.class, args);
    }
}
```

**user/User.java** (the table is called `users`: `user` is a reserved word in PostgreSQL)
```java
package com.example.crud.user;

import jakarta.persistence.*;

@Entity
@Table(name = "users")
public class User {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, unique = true)
    private String email;

    @Column(nullable = false)
    private String password;            // BCrypt hash, never the plain password

    protected User() {}                 // required by JPA

    public User(String email, String password) {
        this.email = email;
        this.password = password;
    }

    public Long getId() { return id; }
    public String getEmail() { return email; }
    public String getPassword() { return password; }
}
```

**user/UserRepository.java**
```java
package com.example.crud.user;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.Optional;

public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByEmail(String email);
    boolean existsByEmail(String email);
}
```

**item/Item.java**
```java
package com.example.crud.item;

import jakarta.persistence.*;
import java.time.Instant;

@Entity
@Table(name = "items")
public class Item {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String title;

    private String description;

    @Column(name = "owner_id", nullable = false)
    private Long ownerId;               // a plain column keeps the example simple (no join needed)

    @Column(nullable = false, updatable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant updatedAt;

    protected Item() {}

    public Item(String title, String description, Long ownerId) {
        this.title = title;
        this.description = description;
        this.ownerId = ownerId;
    }

    @PrePersist
    void onCreate() { createdAt = updatedAt = Instant.now(); }

    @PreUpdate
    void onUpdate() { updatedAt = Instant.now(); }

    public Long getId() { return id; }
    public String getTitle() { return title; }
    public String getDescription() { return description; }
    public Long getOwnerId() { return ownerId; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public void setTitle(String title) { this.title = title; }
    public void setDescription(String description) { this.description = description; }
}
```

**item/ItemRepository.java** (every query is scoped to the owner, so users never see each other's items)
```java
package com.example.crud.item;

import org.springframework.data.jpa.repository.JpaRepository;
import java.util.List;
import java.util.Optional;

public interface ItemRepository extends JpaRepository<Item, Long> {
    List<Item> findByOwnerId(Long ownerId);
    Optional<Item> findByIdAndOwnerId(Long id, Long ownerId);
}
```

**item/ItemDtos.java**
```java
package com.example.crud.item;

import jakarta.validation.constraints.NotBlank;
import java.time.Instant;

public final class ItemDtos {
    private ItemDtos() {}

    public record ItemRequest(@NotBlank String title, String description) {}

    public record ItemResponse(Long id, String title, String description, Instant createdAt, Instant updatedAt) {
        static ItemResponse from(Item i) {
            return new ItemResponse(i.getId(), i.getTitle(), i.getDescription(), i.getCreatedAt(), i.getUpdatedAt());
        }
    }
}
```

**item/ItemController.java**
```java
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

    public ItemController(ItemRepository items) { this.items = items; }

    // The JWT "sub" claim holds the user id (set in JwtService). Spring injects the verified token.
    private static Long userId(Jwt jwt) { return Long.valueOf(jwt.getSubject()); }

    @PostMapping
    public ResponseEntity<ItemResponse> create(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ItemRequest req) {
        Item saved = items.save(new Item(req.title(), req.description(), userId(jwt)));
        return ResponseEntity.status(HttpStatus.CREATED).body(ItemResponse.from(saved));
    }

    @GetMapping
    public List<ItemResponse> list(@AuthenticationPrincipal Jwt jwt) {
        return items.findByOwnerId(userId(jwt)).stream().map(ItemResponse::from).toList();
    }

    @GetMapping("/{id}")
    public ResponseEntity<ItemResponse> get(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id) {
        return items.findByIdAndOwnerId(id, userId(jwt))
                .map(i -> ResponseEntity.ok(ItemResponse.from(i)))
                .orElse(ResponseEntity.notFound().build());
    }

    @PutMapping("/{id}")
    public ResponseEntity<ItemResponse> update(@AuthenticationPrincipal Jwt jwt, @PathVariable Long id,
                                               @Valid @RequestBody ItemRequest req) {
        return items.findByIdAndOwnerId(id, userId(jwt)).map(i -> {
            i.setTitle(req.title());
            i.setDescription(req.description());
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
```

**auth/AuthDtos.java**
```java
package com.example.crud.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {
    private AuthDtos() {}

    public record RegisterRequest(@Email @NotBlank String email, @NotBlank @Size(min = 6) String password) {}
    public record LoginRequest(@NotBlank String email, @NotBlank String password) {}
    public record UserResponse(Long id, String email) {}
    public record TokenResponse(String token) {}
}
```

**auth/JwtService.java** (creates the signed token; verification is done by Spring Security's `JwtDecoder`, see `SecurityConfig`)
```java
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

    public JwtService(JwtEncoder encoder, @Value("${app.jwt.expiry-minutes}") long expiryMinutes) {
        this.encoder = encoder;
        this.expiryMinutes = expiryMinutes;
    }

    public String createToken(Long userId, String email) {
        Instant now = Instant.now();
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(String.valueOf(userId))
                .claim("email", email)
                .issuedAt(now)
                .expiresAt(now.plus(expiryMinutes, ChronoUnit.MINUTES))
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
    }
}
```

**auth/AuthController.java**
```java
package com.example.crud.auth;

import com.example.crud.auth.AuthDtos.*;
import com.example.crud.user.User;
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

    public AuthController(UserRepository users, PasswordEncoder encoder, JwtService jwt) {
        this.users = users;
        this.encoder = encoder;
        this.jwt = jwt;
    }

    @PostMapping("/register")
    public ResponseEntity<?> register(@Valid @RequestBody RegisterRequest req) {
        if (users.existsByEmail(req.email())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", "Email already registered"));
        }
        User saved = users.save(new User(req.email(), encoder.encode(req.password())));
        return ResponseEntity.status(HttpStatus.CREATED).body(new UserResponse(saved.getId(), saved.getEmail()));
    }

    @PostMapping("/login")
    public ResponseEntity<?> login(@Valid @RequestBody LoginRequest req) {
        return users.findByEmail(req.email())
                .filter(u -> encoder.matches(req.password(), u.getPassword()))
                .<ResponseEntity<?>>map(u -> ResponseEntity.ok(new TokenResponse(jwt.createToken(u.getId(), u.getEmail()))))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Bad credentials")));
    }
}
```

**config/SecurityConfig.java** (the whole JWT story: which URLs are public, how a token is signed and verified)
```java
package com.example.crud.config;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

@Configuration
public class SecurityConfig {

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)                       // stateless API with a bearer token, no cookies
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .requestMatchers("/auth/**").permitAll()
                .requestMatchers("/actuator/health/**").permitAll()      // K8s probes
                .anyRequest().authenticated())
            .oauth2ResourceServer(o -> o.jwt(Customizer.withDefaults())); // checks "Authorization: Bearer <token>"
        return http.build();
    }

    @Bean
    PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(); }

    // HS256 needs a key of at least 32 bytes. `openssl rand -base64 48` (§7.1) gives 64.
    @Bean
    SecretKey jwtKey(@Value("${app.jwt.secret}") String secret) {
        byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) throw new IllegalStateException("JWT_SECRET must be at least 32 characters");
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    JwtEncoder jwtEncoder(SecretKey jwtKey) {                            // signs tokens at login
        return new NimbusJwtEncoder(new ImmutableSecret<>(jwtKey));
    }

    @Bean
    JwtDecoder jwtDecoder(SecretKey jwtKey) {                            // verifies signature + expiry on every request
        return NimbusJwtDecoder.withSecretKey(jwtKey).macAlgorithm(MacAlgorithm.HS256).build();
    }
}
```

> **How a request is checked.** `/auth/**` and the health probes are open. Everything else needs `Authorization: Bearer <token>`. Spring Security's resource-server filter verifies the signature and expiry with the `JwtDecoder`, and puts the token into the controller as `@AuthenticationPrincipal Jwt jwt`. A missing or bad token gives `401` before your controller runs.

**Run it locally** (needs a Postgres, so use compose in §2, or just the database):

```bash
docker run -d --name pg -e POSTGRES_USER=crud -e POSTGRES_PASSWORD=crud -e POSTGRES_DB=crudapp -p 5432:5432 postgres:17-alpine
export JWT_SECRET="$(openssl rand -base64 48)"
mvn spring-boot:run
```

**Test** (via compose in §2, or the command above):
```bash
curl -X POST localhost:8080/auth/register -H 'Content-Type: application/json' -d '{"email":"a@b.com","password":"secret1"}'
TOKEN=$(curl -s -X POST localhost:8080/auth/login -H 'Content-Type: application/json' -d '{"email":"a@b.com","password":"secret1"}' | jq -r .token)
curl -X POST localhost:8080/items -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' -d '{"title":"first"}'
curl localhost:8080/items -H "Authorization: Bearer $TOKEN"
curl -i localhost:8080/items            # no token -> 401
```

(Note the password is at least 6 characters because of the `@Size(min = 6)` rule.)

---
## 2. Docker

### Core concepts

| Concept | What it is |
|---|---|
| **Image** | Read-only, layered template (your app + runtime + deps). Built from a Dockerfile. |
| **Container** | A running instance of an image (an isolated process using Linux namespaces + cgroups). |
| **Volume** | Docker-managed persistent storage that outlives containers. |
| **Network** | Virtual network so containers can talk to each other (by name on user-defined networks). |
| **Registry** | Where images are stored/pulled (Docker Hub, GHCR, etc.). |

### Dockerfile (multi-stage: build with Maven, run on a small JRE)

A JVM app needs a JDK + Maven to **build**, but only a JRE to **run**. A multi-stage build keeps the final image small (no Maven, no source, no `~/.m2`).

**Dockerfile**
```dockerfile
# ---- stage 1: build the jar ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
RUN mvn -B -q dependency:go-offline          # layer cached unless pom.xml changes
COPY src ./src
RUN mvn -B -q -DskipTests package

# ---- stage 2: run it ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S app -G app
COPY --from=build /build/target/crud-1.0.jar app.jar
USER app                                      # don't run as root
EXPOSE 8080
# Size the heap from the container's memory limit (75% of it), not from the host's RAM
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "app.jar"]
```

**.dockerignore**
```
target
.git
.idea
*.iml
```

> The jar name comes from the pom: `artifactId` + `version` = `crud-1.0.jar`. If you change either, change the `COPY` line.

### Images

```bash
docker build -t youruser/crud-app:1.0 .
docker images                       # list
docker image rm <id>                # delete
docker login && docker push youruser/crud-app:1.0
docker history youruser/crud-app:1.0   # see layers
```

> Building on an Apple Silicon Mac for x86 droplets? Use `docker build --platform linux/amd64 ...`

### Containers

```bash
docker run -d --name api -p 8080:8080 youruser/crud-app:1.0   # -p host:container (needs a DB + JWT_SECRET, see compose below)
docker ps            # running   (docker ps -a = all)
docker logs -f api
docker exec -it api sh
docker stop api && docker rm api
```

### Volumes

```bash
docker volume create pg-data
docker run -d --name pg -e POSTGRES_PASSWORD=crud -v pg-data:/var/lib/postgresql/data postgres:17-alpine
docker volume ls
docker volume inspect pg-data
```
Bind mount (host folder → container): `-v $(pwd)/data:/var/lib/postgresql/data`

### Networks

```bash
docker network create appnet
docker run -d --name postgres --network appnet -v pg-data:/var/lib/postgresql/data \
  -e POSTGRES_USER=crud -e POSTGRES_PASSWORD=crud -e POSTGRES_DB=crudapp postgres:17-alpine
docker run -d --name api --network appnet -p 8080:8080 \
  -e SPRING_DATASOURCE_URL=jdbc:postgresql://postgres:5432/crudapp \
  -e SPRING_DATASOURCE_USERNAME=crud -e SPRING_DATASOURCE_PASSWORD=crud \
  -e JWT_SECRET="$(openssl rand -base64 48)" youruser/crud-app:1.0
docker network ls
docker network inspect appnet
```
Drivers: `bridge` (default, single host), `host` (shares host network), `none`, `overlay` (multi-host/Swarm).
On a **user-defined** bridge, containers resolve each other by **name** (`postgres`).

### docker-compose (run everything locally)

**docker-compose.yml**
```yaml
services:
  postgres:
    image: postgres:17-alpine
    environment:
      POSTGRES_USER: crud
      POSTGRES_PASSWORD: crud          # local dev ONLY. In the cluster the secret is created with kubectl (§7.1)
      POSTGRES_DB: crudapp
    volumes: [pg-data:/var/lib/postgresql/data]
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U crud -d crudapp"]
      interval: 5s
      timeout: 3s
      retries: 10
  api:
    build: .
    image: youruser/crud-app:1.0
    ports: ["8080:8080"]
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/crudapp
      SPRING_DATASOURCE_USERNAME: crud
      SPRING_DATASOURCE_PASSWORD: crud
      JWT_SECRET: local-dev-secret-local-dev-secret-0123456789   # local dev ONLY, must be 32+ chars
    depends_on:
      postgres:
        condition: service_healthy     # wait until Postgres accepts connections
volumes:
  pg-data:
```
```bash
docker compose up -d --build
docker compose logs -f api
docker compose down          # add -v to also delete volumes
```

Push the image so the cluster can pull it:
```bash
docker push youruser/crud-app:1.0
```

---

## 3. Kubernetes fundamentals

Docker runs containers on **one** machine. Kubernetes (K8s) runs them across **many** machines and keeps them healthy: scheduling, self-healing, scaling, rolling updates, service discovery.

You describe **desired state** in YAML; K8s controllers continuously reconcile **actual state** to match it.

### Internal architecture

```
                 ┌────────────── CONTROL PLANE (master) ──────────────┐
 kubectl ──────► │ kube-apiserver  ◄──►  etcd (cluster state DB)      │
                 │ kube-scheduler (picks node for new pods)           │
                 │ controller-manager (reconcile loops: RS, node...)  │
                 └───────────────────────┬────────────────────────────┘
                                         │
              ┌──────────────────────────┴───────────────────────┐
        ┌─────▼──────── WORKER NODE ───────┐      ┌─────── WORKER NODE ───────┐
        │ kubelet (runs/monitors pods)     │ ...  │ kubelet                   │
        │ kube-proxy (service networking)  │      │ kube-proxy                │
        │ container runtime (containerd)   │      │ containerd                │
        │  [Pod] [Pod] [Pod]               │      │  [Pod] [Pod]              │
        └──────────────────────────────────┘      └───────────────────────────┘
```

| Component | Role |
|---|---|
| **kube-apiserver** | Front door. Every command/component talks to it (REST). |
| **etcd** | Key-value store holding all cluster state. |
| **scheduler** | Assigns unscheduled pods to nodes (resources, affinity, taints). |
| **controller-manager** | Runs controllers (ReplicaSet, Node, Deployment…) that reconcile state. |
| **kubelet** | Node agent; starts containers via the runtime and reports status. |
| **kube-proxy** | Programs iptables/IPVS so Services route to pods. |
| **container runtime** | containerd/CRI-O; actually runs containers. |

**k3s** is a lightweight, single-binary K8s distro (great for small VPSes). It bundles: SQLite/etcd, containerd, Traefik ingress, CoreDNS, metrics-server, local-path storage provisioner, and ServiceLB. "Server" = master, "agent" = worker.

---

## 4. Build the cluster: 2 DigitalOcean droplets + k3s

> **Size matters more than with Node.** A JVM plus Postgres plus k3s itself will not be comfortable in 1 GB. Use **at least 2 GB RAM on both droplets** (4 GB on the master is nicer).

### 4.1 Create the droplets
1. Sign up at digitalocean.com → **Create → Droplets**.
2. Image: **Ubuntu 24.04**. Size: **2 GB RAM / 1 vCPU** minimum for each.
3. **Same region and same VPC** for both (they get private IPs, e.g. `10.x.x.x`).
4. Auth: add your **SSH key**. Name them `k3s-master` and `k3s-worker`.
5. Note: master public IP (`MASTER_PUB`), master private IP (`MASTER_PRIV`), worker private IP (`WORKER_PRIV`).

### 4.2 Firewall (Networking → Firewalls)
Apply to both droplets.

| Port | Proto | Source | Why |
|---|---|---|---|
| 22 | TCP | your IP | SSH |
| 6443 | TCP | your IP + worker | K8s API |
| 8472 | UDP | the two droplets | Flannel VXLAN (pod network) |
| 10250 | TCP | the two droplets | kubelet |
| 80 | TCP | anywhere | HTTP, and the Let's Encrypt validation request (**must be open**) |
| 443 | TCP | anywhere | HTTPS |

### 4.3 Install the master (server)
```bash
ssh root@MASTER_PUB
curl -sfL https://get.k3s.io | sh -s - \
  --tls-san MASTER_PUB \
  --node-ip MASTER_PRIV \
  --advertise-address MASTER_PRIV \
  --flannel-iface eth1          # eth1 = VPC interface on DO (check with `ip a`)
sudo k3s kubectl get nodes      # should show Ready
sudo cat /var/lib/rancher/k3s/server/node-token   # copy this token
```

### 4.4 Install the worker (agent)
```bash
ssh root@WORKER_PUB
curl -sfL https://get.k3s.io | \
  K3S_URL=https://MASTER_PRIV:6443 \
  K3S_TOKEN=<token-from-master> \
  sh -s - --node-ip WORKER_PRIV --flannel-iface eth1
```
Back on the master: `sudo k3s kubectl get nodes -o wide` → two nodes `Ready`.

### 4.5 Get the kubeconfig onto your laptop
```bash
scp root@MASTER_PUB:/etc/rancher/k3s/k3s.yaml ~/k3s.yaml
sed -i 's/127.0.0.1/MASTER_PUB/' ~/k3s.yaml        # macOS: sed -i '' ...
export KUBECONFIG=~/k3s.yaml
kubectl get nodes
```
(Install kubectl first: https://kubernetes.io/docs/tasks/tools/). To keep it permanent, merge into `~/.kube/config` or add the `export` to your shell profile.

### 4.6 SSH into a node and see what's running

`kubectl` shows what Kubernetes *believes* is running. SSH shows what the node is *actually* doing. Try `kubectl` first. SSH in when a node itself looks wrong: `NotReady`, a pod stuck in `ContainerCreating`, a full disk, or k3s errors. A JVM that is killed for using too much memory (`OOMKilled`) is the most common reason on small droplets.

**1. Find which node the pod is on, then connect to that node**
```bash
kubectl get pods -n crud -o wide        # the NODE column says k3s-master or k3s-worker
ssh root@MASTER_PUB                     # or WORKER_PUB
ssh -i ~/.ssh/my_key root@WORKER_PUB    # if your key isn't the default one
```

**2. On the master: `kubectl` works locally**
```bash
sudo k3s kubectl get nodes -o wide
sudo k3s kubectl get pods -A -o wide     # every pod, every namespace, with node + IP
```
> The **worker** only runs the k3s *agent*. It has no admin kubeconfig, so `k3s kubectl` there usually fails with "connection refused". Use `crictl` (next step) or run `kubectl` from your laptop.

**3. On any node: see the containers running on that node**

k3s uses **containerd**, not Docker, so `docker ps` shows nothing. Use `crictl`:
```bash
sudo k3s crictl pods                                   # pod sandboxes on THIS node
sudo k3s crictl ps                                     # running containers (add -a to include exited ones)
sudo k3s crictl ps --label io.kubernetes.pod.namespace=crud
sudo k3s crictl logs --tail 50 -f <container-id>       # last 50 lines, then follow
sudo k3s crictl stats                                  # CPU / memory per container (watch the JVM)
sudo k3s crictl images                                 # images already pulled on this node
```
> Look, don't fix, from here. To restart something properly use `kubectl delete pod <pod> -n crud` from your laptop.

**4. Is the node itself healthy?**
```bash
sudo systemctl status k3s              # master  (the worker's service is called k3s-agent)
sudo systemctl status k3s-agent        # worker
sudo journalctl -u k3s -n 100 --no-pager
sudo journalctl -u k3s-agent -f
uptime && free -h && df -h             # load, memory, disk (a full disk breaks pulls and pods)
dmesg -T | grep -i -E 'killed process|out of memory' | tail    # the kernel's OOM killer
```

**No SSH? Use a debug pod on the node** (run from your laptop):
```bash
kubectl debug node/k3s-worker -it --image=busybox     # inside: the node's filesystem is at /host
kubectl delete pod node-debugger-<suffix>             # clean it up when you're done
```

---

## 5. Kubernetes objects (what you'll deploy)

| Object | Purpose |
|---|---|
| **Pod** | Smallest unit; one or more containers sharing network/storage. Ephemeral — gets a new IP when recreated. |
| **ReplicaSet (RS)** | Ensures N identical pods are running. Rarely created directly. |
| **Deployment** | Manages ReplicaSets; adds **rolling updates and rollbacks**. Use for stateless apps (our Spring Boot API). |
| **Service** | Stable virtual IP + DNS name in front of pods (selected by labels). Types: `ClusterIP` (internal, default), `NodePort`, `LoadBalancer`, headless (`clusterIP: None`, per-pod DNS). |
| **StatefulSet** | Like Deployment but for stateful apps: stable names (`postgres-0`), ordered start/stop, **its own PVC per pod**. Our PostgreSQL. |
| **HPA** | HorizontalPodAutoscaler: scales replicas by CPU/memory (needs metrics-server + resource requests). |
| **ConfigMap / Secret** | Config / sensitive config injected as env vars or files. |
| **PVC / PV / StorageClass** | Request & provision persistent storage (k3s default: `local-path`). |
| **Namespace** | Logical partition of cluster resources. |
| **IngressClass / Ingress** | The older way to expose HTTP(S) Services: one object with hosts, paths and TLS, handled by an ingress controller (Traefik in k3s). Used in §7. |
| **GatewayClass** | Says *which controller* handles Gateways. In k3s that is Traefik (`traefik.io/gateway-controller`). |
| **Gateway** | The public entrance: which ports and hostnames to listen on, and which TLS certificate to use. |
| **HTTPRoute** | Routing rules attached to a Gateway: "host `crud.example.com`, path `/` → Service `crud-app`". |
| **ClusterIssuer / Certificate** (cert-manager) | "Get certificates from Let's Encrypt" and the certificate itself, stored in a TLS Secret and renewed automatically. |

Relationship: `Deployment → ReplicaSet → Pods`, `Service → (label selector) → Pods`, `Ingress → Service`, or `HTTPRoute → Gateway` and `HTTPRoute → Service`.

---

## 6. Kompose: from docker-compose to Kubernetes YAML

### 6.1 What it is

**Kompose** (`kubernetes/kompose`) reads a `docker-compose.yml` and **writes Kubernetes manifests** from it. It is a one-time *generator*, not something that runs in your cluster: you run it, read what it wrote, fix it and apply it with `kubectl`. It is useful for a first draft from a working Compose file (like the one in §2). It is **not** a way to get a production-ready deployment.

### 6.2 Install

```bash
# Linux (check https://github.com/kubernetes/kompose/releases for the latest)
curl -L https://github.com/kubernetes/kompose/releases/download/v1.37.0/kompose-linux-amd64 -o kompose
chmod +x kompose && sudo mv kompose /usr/local/bin/
# macOS:   brew install kompose
kompose version
```

### 6.3 How it works

Kompose parses the Compose file, then **maps each Compose concept to a Kubernetes object**:

| In `docker-compose.yml` | Becomes | Notes |
|---|---|---|
| a **service** | a **Deployment** (default) | `--controller statefulset` picks another kind |
| `image:` | the container `image` | With **only** `build: .` the image becomes just the service name, which no cluster can pull. **Always set `image:`** and push it |
| `ports:` | a **Service** (+ `containerPort`) | `ClusterIP` unless you set the label `kompose.service.type` |
| `expose:` | a **Service**, no host port | The way to get a Service for a container that publishes nothing (like Postgres) |
| a service with **neither** | **no Service at all** | Kompose only warns |
| `environment:` | `env:` entries | **As plain text** in the Deployment |
| `env_file:` | a **ConfigMap** | **Every value, secrets included, lands in a ConfigMap**, which is not secret at all |
| a named **volume** | a **PersistentVolumeClaim** | Default size **100Mi**. Set it with the label `kompose.volume.size: 2Gi` on the volume |
| `healthcheck:` | a `livenessProbe` | |
| **`depends_on:`** (even with `condition: service_healthy`) | **dropped** | Kubernetes has no start order. Spring Boot's connection pool fails at startup if Postgres isn't up, the pod crashes and is restarted until Postgres is ready |
| a label `kompose.service.expose: "host"` | an **Ingress** | |

> **Not run for this guide.** The Node.js guide showed real Kompose output because it was run. I could not run Kompose in the environment where I wrote this one (no network access), so the table above is the documented behaviour, **not** output I captured. Run `kompose convert -o out` yourself on §6.4 and compare: it takes a minute.

### 6.4 Try it on our Compose file

Use the Compose file from §2, but make two edits so Kompose can do something useful with it: give Postgres `expose:`, and add the Ingress hint label to the API.

**`kompose/docker-compose.yml`**

```yaml
services:
  postgres:
    image: postgres:17-alpine
    expose: ["5432"]                         # gives Postgres a Service named "postgres"
    environment:
      POSTGRES_USER: crud
      POSTGRES_PASSWORD: crud
      POSTGRES_DB: crudapp
    volumes: [pg-data:/var/lib/postgresql/data]
  api:
    image: youruser/crud-app:1.0
    ports: ["8080:8080"]
    environment:
      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/crudapp
      SPRING_DATASOURCE_USERNAME: crud
      SPRING_DATASOURCE_PASSWORD: crud
      JWT_SECRET: local-dev-secret-local-dev-secret-0123456789
    labels:
      kompose.service.expose: "crud.example.com"
      kompose.service.type: clusterip
volumes:
  pg-data:
    labels:
      kompose.volume.size: 2Gi
```

```bash
kompose convert -o out      # -o out writes into the existing folder "out"  (mkdir out first)
kompose convert --controller statefulset -o out    # StatefulSet + volumeClaimTemplates instead of Deployment + PVC
kompose convert -c -o chart                         # a Helm chart skeleton (see §10.9)
```

**What to check in the generated YAML** (this is what you would have to fix before using it for real):

| Problem | Why it matters |
|---|---|
| `POSTGRES_PASSWORD`, `SPRING_DATASOURCE_PASSWORD` and `JWT_SECRET` appear as **plain `env` values** | Secrets in YAML (and in Git). We want `secretRef` (§7.1) |
| No **namespace** | Everything lands in `default` |
| Postgres is a **Deployment** with a PVC | Works for one replica; a StatefulSet is the right kind (§7.2) |
| Postgres mounts the volume at `/var/lib/postgresql/data` directly | The `local-path` volume contains a `lost+found`-style directory on some storage and Postgres refuses to start in a non-empty directory. We set `PGDATA` to a subfolder (§7.2) |
| No readiness/startup probes and no resource requests/limits | A JVM needs a `startupProbe` and a memory limit (§7.3) |
| `depends_on` is gone | Expected. The app retries by restarting |

### 6.5 When to use it

| Use Kompose to… | Don't rely on it for… |
|---|---|
| Get a **first draft** quickly from an existing Compose file | **Secrets** |
| **Learn** which Kubernetes object matches which Compose line | Start order, health, resource sizing, security settings |
| Convert a **many-service** file once, then maintain the YAML by hand | Anything you'll keep re-converting: your hand edits are overwritten. For repeatable packaging use **Helm** (§10) |

That is why this guide's hand-written YAML in §7 differs from Kompose's output: a namespace, a headless Service and a StatefulSet for Postgres, a Secret created by `kubectl`, probes, resources, an HPA, and an Ingress or Gateway in front.

---
## 7. Deploy the app with plain YAML and an Ingress

Create a folder `k8s/` for the YAML files. **Secrets are the exception: they are never written to a file.** You create them with `kubectl` straight in the cluster, so nothing sensitive ever sits in the repo or gets pushed to GitHub.

### 7.1 Namespace (YAML) + Secrets (command line)

**k8s/00-namespace.yaml**
```yaml
apiVersion: v1
kind: Namespace
metadata:
  name: crud
```
```bash
kubectl apply -f k8s/00-namespace.yaml
```

Now create **two** Secrets: one for Postgres itself (`db-secret`) and one for the app (`app-secret`). The database password goes into both, so generate it once in a shell variable. The namespace must exist first.

```bash
DB_PASS="$(openssl rand -hex 16)"        # hex = letters and digits only, safe inside a JDBC URL

kubectl -n crud create secret generic db-secret \
  --from-literal=POSTGRES_USER=crud \
  --from-literal=POSTGRES_PASSWORD="$DB_PASS" \
  --from-literal=POSTGRES_DB=crudapp

kubectl -n crud create secret generic app-secret \
  --from-literal=JWT_SECRET="$(openssl rand -base64 48)" \
  --from-literal=SPRING_DATASOURCE_URL="jdbc:postgresql://postgres-0.postgres.crud.svc.cluster.local:5432/crudapp" \
  --from-literal=SPRING_DATASOURCE_USERNAME=crud \
  --from-literal=SPRING_DATASOURCE_PASSWORD="$DB_PASS"

unset DB_PASS
```

| Part | Meaning |
|---|---|
| `-n crud` | Create it in the `crud` namespace (same one as the Deployment) |
| `create secret generic app-secret` | A Secret of type `Opaque`, named `app-secret` (the name the Deployment's `secretRef` uses) |
| `--from-literal=KEY=VALUE` | One key/value pair; each key becomes an environment variable in the pod |
| `SPRING_DATASOURCE_*` | Spring Boot reads these as `spring.datasource.url/username/password` (relaxed binding, §1), so the image needs no change |
| `postgres-0.postgres.crud.svc.cluster.local` | Pod `postgres-0` of the headless Service `postgres` (§7.2) in namespace `crud` |
| `$(openssl rand -base64 48)` | The shell pastes in a fresh random string. You never type or see it, and it is not in the repo. 48 random bytes become a 64-character key, above the 32 the app requires |

The Deployment in §7.3 uses `envFrom: secretRef: app-secret`, which turns every key in the Secret into an env var. The Postgres StatefulSet in §7.2 does the same with `db-secret`.

**Check it** (values are hidden unless you ask for them):
```bash
kubectl -n crud get secret app-secret db-secret        # exist? shows type and key count
kubectl -n crud describe secret app-secret             # key names + sizes, NOT the values
kubectl -n crud get secret app-secret -o jsonpath='{.data.SPRING_DATASOURCE_URL}' | base64 -d; echo
```

> **Base64 is encoding, not encryption.** Anyone who can run `get secret` in this namespace can read every value. Protect your kubeconfig like a password.

**Rotate the JWT key later.** `kubectl patch` changes one key and leaves the rest alone, and nothing is saved to disk:
```bash
kubectl -n crud patch secret app-secret -p "{\"stringData\":{\"JWT_SECRET\":\"$(openssl rand -base64 48)\"}}"
kubectl -n crud rollout restart deployment/crud-app      # env vars are read only when a pod starts
```
Rotating `JWT_SECRET` invalidates every issued token, so all users have to log in again.

> **Do not rotate the database password the same way.** Postgres stored the password in its data directory on the first start, so changing only the Secret makes the app fail to log in. To change it: run `ALTER USER crud PASSWORD '…'` inside Postgres (`kubectl -n crud exec -it postgres-0 -- psql -U crud crudapp`), then patch **both** Secrets and restart the app.

Delete them: `kubectl -n crud delete secret app-secret db-secret`.

> **Keep it out of Git:** add `*secret*.yaml` to `.gitignore` in case someone later saves one by habit. If you ever want secrets *in* Git, encrypt them first (Sealed Secrets or SOPS, see §12).

### 7.2 PostgreSQL as a StatefulSet (+ headless Service)

**k8s/10-postgres.yaml**
```yaml
apiVersion: v1
kind: Service
metadata:
  name: postgres
  namespace: crud
spec:
  clusterIP: None            # headless → gives the pod DNS: postgres-0.postgres
  selector:
    app: postgres
  ports:
    - port: 5432
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: postgres
  namespace: crud
spec:
  serviceName: postgres
  replicas: 1
  selector:
    matchLabels:
      app: postgres
  template:
    metadata:
      labels:
        app: postgres
    spec:
      containers:
        - name: postgres
          image: postgres:17-alpine
          ports:
            - containerPort: 5432
          envFrom:
            - secretRef:
                name: db-secret              # POSTGRES_USER / POSTGRES_PASSWORD / POSTGRES_DB
          env:
            - name: PGDATA                   # a SUBFOLDER of the volume: a fresh volume root is not
              value: /var/lib/postgresql/data/pgdata   # empty on some storage and Postgres refuses to start in it
          volumeMounts:
            - name: data
              mountPath: /var/lib/postgresql/data
          readinessProbe:                    # the app only connects once Postgres accepts connections
            exec:
              command: ["sh", "-c", "pg_isready -U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\""]
            initialDelaySeconds: 5
            periodSeconds: 5
          resources:
            requests: { cpu: 100m, memory: 256Mi }
            limits:   { memory: 512Mi }
  volumeClaimTemplates:        # one PVC per pod, survives pod restarts
    - metadata:
        name: data
      spec:
        accessModes: ["ReadWriteOnce"]
        storageClassName: local-path
        resources:
          requests:
            storage: 2Gi
```

> `POSTGRES_USER/PASSWORD/DB` are only used **the first time** the data directory is empty. If you change `db-secret` later, the database inside the volume doesn't change (see the rotation warning in §7.1). Starting over means deleting the volume: `kubectl -n crud delete pvc data-postgres-0`.
>
> The image is pinned to `17`. Postgres 18 images moved the data directory layout, so don't just bump the tag on an existing volume.

### 7.3 App Deployment + Service (ClusterIP)
**20-app.yaml**
```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: crud-app
  namespace: crud
spec:
  replicas: 2
  selector:
    matchLabels:
      app: crud-app
  template:
    metadata:
      labels:
        app: crud-app
    spec:
      containers:
        - name: api
          image: youruser/crud-app:1.0     # <-- your pushed image
          ports:
            - containerPort: 8080
          envFrom:
            - secretRef:
                name: app-secret
          resources:
            requests: { cpu: 250m, memory: 384Mi }
            limits:   { cpu: 1000m, memory: 512Mi }     # JAVA_TOOL_OPTIONS in the image sizes the heap to 75% of this
          startupProbe:                    # a JVM needs time to start; until this passes, the other probes wait
            httpGet: { path: /actuator/health/liveness, port: 8080 }
            periodSeconds: 5
            failureThreshold: 36           # up to 36 x 5s = 3 minutes
          readinessProbe:                  # traffic only when ready (this one includes the database)
            httpGet: { path: /actuator/health/readiness, port: 8080 }
            periodSeconds: 10
          livenessProbe:                   # restart if it hangs (does NOT depend on the database)
            httpGet: { path: /actuator/health/liveness, port: 8080 }
            periodSeconds: 10
---
apiVersion: v1
kind: Service
metadata:
  name: crud-app
  namespace: crud
spec:                          # no `type:` → ClusterIP: reachable only inside the cluster.
  selector:                    # The Ingress (§7.5) is the only public entrance.
    app: crud-app
  ports:
    - port: 80
      targetPort: 8080
```

> **Why three probes?** `startupProbe` gives the JVM time to boot without letting `livenessProbe` kill it. After that, `readinessProbe` removes a pod from the Service when it can't serve (Spring's readiness group), and `livenessProbe` restarts it if it is stuck. Spring Boot's *liveness* group deliberately ignores the database, so a Postgres outage doesn't make Kubernetes restart every API pod in a loop.
>
> **First start with 2 replicas.** `ddl-auto: update` makes the tables on start-up. If both pods start at the same instant against an empty database they can race creating the same table, and one may crash once and be restarted. It then works. To avoid even that: `kubectl -n crud scale deployment crud-app --replicas=1` for the first start, then scale up (real projects use Flyway/Liquibase, §12).

> Private Docker Hub repo? Create a pull secret the same way, from the command line (never a YAML file):
> `kubectl create secret docker-registry regcred -n crud --docker-username=... --docker-password=... ` and add `imagePullSecrets: [{name: regcred}]` to the pod spec.

### 7.4 HPA
**30-hpa.yaml**
```yaml
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: crud-app
  namespace: crud
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: crud-app
  minReplicas: 2
  maxReplicas: 4               # each pod needs ~512 Mi; a 2 GB node only has room for a few
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: 60
```
> A JVM uses a lot of CPU while *starting*, which can make the HPA scale up for a minute and then back down. That is normal.

### 7.5 The entrance: an Ingress (Traefik)

k3s already runs **Traefik** as its Ingress controller and registers an `IngressClass` called `traefik`. Its Service is `type: LoadBalancer`, and k3s's built-in **ServiceLB** makes ports 80/443 listen on every node's public IP, so **no cloud load balancer is needed**.

**Step 0: a DNS record.** Create an **A record** `crud.YOUR_DOMAIN` → `MASTER_PUB` at your DNS provider (Let's Encrypt can only issue a certificate for a name that points at your server). Check it: `dig +short crud.YOUR_DOMAIN`.

**Step 1: check the class exists.**

```bash
kubectl get ingressclass          # traefik   traefik.io/ingress-controller
```

**Step 2: the Ingress.**

**`k8s/ingress/50-ingress.yaml`**

```yaml
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: crud-app
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-staging   # cert-manager sees this and requests the certificate
spec:
  ingressClassName: traefik          # k3s ships Traefik with this class
  tls:
    - hosts: [crud.YOUR_DOMAIN]
      secretName: crud-tls           # Secret that cert-manager creates and renews
  rules:
    - host: crud.YOUR_DOMAIN
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: crud-app
                port:
                  number: 80
```

| Field | Meaning |
|---|---|
| `ingressClassName: traefik` | Handled by Traefik |
| `annotations: cert-manager.io/cluster-issuer` | Tells cert-manager (§7.6) to get a certificate for this Ingress, using that issuer |
| `tls[].hosts` + `secretName` | The hostname on the certificate and the Secret where it is stored (cert-manager creates and renews it). Until it exists Traefik serves its built-in default certificate |
| `rules[].host` | Only requests for this hostname match |
| `paths[].path: /` with `Prefix` | Everything under `/` |
| `backend.service` | The Service from §7.3 and its port (**80**, not the container's 8080) |

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/ingress/50-ingress.yaml        # macOS: sed -i '' ...
```

### 7.6 HTTPS with Let's Encrypt (cert-manager)

cert-manager asks Let's Encrypt for a certificate, proves you own the domain, stores it in the `crud-tls` Secret, and renews it before it expires. The proof is **HTTP-01**: Let's Encrypt requests `http://crud.YOUR_DOMAIN/.well-known/acme-challenge/<token>`, and cert-manager answers it through a **temporary Ingress** (and a tiny pod) that it creates. That is why **port 80 must be open** in the firewall (§4.2).

**1. Install cert-manager** (uses Helm: [install it](https://helm.sh/docs/intro/install/) first if needed; §10 explains Helm properly):

```bash
helm repo add jetstack https://charts.jetstack.io && helm repo update
helm install cert-manager jetstack/cert-manager \
  --namespace cert-manager --create-namespace --version v1.21.3 \
  --set crds.enabled=true
kubectl -n cert-manager rollout status deployment/cert-manager-webhook
```

(v1.21.3 is the version used in your earlier guide. Check <https://cert-manager.io/docs/installation/helm/> for the newest one before you install.)

**2. Two "issuers".** Use **staging** first: Let's Encrypt's real server limits repeated failures, and a staging certificate is not trusted by browsers but proves the whole chain works.

**`k8s/ingress/40-issuers.yaml`**

```yaml
# Two Let's Encrypt accounts. Use "staging" first (browsers don't trust it, but it has no strict rate limits).
# The solver answers the HTTP-01 challenge by creating a temporary Ingress handled by Traefik.
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-staging
spec:
  acme:
    server: https://acme-staging-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-staging-account
    solvers:
      - http01:
          ingress:
            ingressClassName: traefik
---
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-prod
spec:
  acme:
    server: https://acme-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-prod-account
    solvers:
      - http01:
          ingress:
            ingressClassName: traefik
```

```bash
sed -i 's#YOUR_EMAIL#<you@example.com>#' k8s/ingress/40-issuers.yaml
```

**3. Apply, in this order** (the app from §7.2–§7.4 should already be running):

```bash
kubectl apply -f k8s/ingress/40-issuers.yaml
kubectl apply -f k8s/ingress/50-ingress.yaml     # the annotation triggers the certificate request
kubectl -n crud get ingress,certificate
kubectl -n crud get certificate -w               # READY turns True after ~1 minute (Ctrl+C to stop)
```

You never write a `Certificate` yourself: because the Ingress has the `cert-manager.io/cluster-issuer` annotation and a `tls:` block, cert-manager creates it for you. (§10.7 walks through exactly how, step by step, and what changes when the Ingress comes from a Helm chart.)

**4. Switch to a real certificate.** Once the staging one is `READY`, change the annotation to `letsencrypt-prod`, delete the staging Secret so a new certificate is requested, and wait again:

```bash
sed -i 's#cluster-issuer: letsencrypt-staging#cluster-issuer: letsencrypt-prod#' k8s/ingress/50-ingress.yaml
kubectl apply -f k8s/ingress/50-ingress.yaml
kubectl -n crud delete secret crud-tls
kubectl -n crud get certificate -w
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness          # 200, and no certificate warning
```

(While you test with staging, use `curl -k`, because browsers and curl don't trust the staging CA.)

### 7.7 Apply & test

```bash
kubectl apply -f k8s/00-namespace.yaml
# create the two Secrets ONCE: run the `kubectl create secret` commands from §7.1 (nothing to apply from a file)
kubectl -n crud get secret app-secret db-secret       # confirm they exist before anything starts
kubectl apply -f k8s/10-postgres.yaml
kubectl -n crud rollout status statefulset/postgres
kubectl apply -f k8s/20-app.yaml -f k8s/30-hpa.yaml
kubectl -n crud rollout status deployment/crud-app    # the JVM takes a while: be patient
kubectl -n crud get all

# entrance + HTTPS: DNS record, then §7.5 and §7.6
kubectl -n crud get ingress,certificate

curl https://crud.YOUR_DOMAIN/actuator/health/readiness     # {"status":"UP"}   (add -k while using the staging certificate)
```

Then repeat the register/login/items `curl` commands from section 1, replacing `localhost:8080` with `https://crud.YOUR_DOMAIN`.

If something doesn't work, see "Common failures" in §11.

**Update the app (rolling update) / rollback**

```bash
kubectl -n crud set image deployment/crud-app api=youruser/crud-app:1.1
kubectl -n crud rollout status deployment/crud-app
kubectl -n crud rollout undo deployment/crud-app
```

**Scale manually**

```bash
kubectl -n crud scale deployment crud-app --replicas=3   # HPA will override within its min/max
```

---

## 8. Ingress vs Gateway API

Both do the same job: **send traffic from outside the cluster to a Service inside it**. Everything behind them (Deployment, Service, Pods) is identical. The difference is *how you describe the entrance*.

### 8.1 Side by side

| | **Ingress** (`networking.k8s.io/v1`) | **Gateway API** (`gateway.networking.k8s.io/v1`) |
|---|---|---|
| **Objects** | One: `Ingress` (+ an `IngressClass` naming the controller) | Three roles: `GatewayClass` (which controller), `Gateway` (the entrance), `HTTPRoute` (the rules). Also `GRPCRoute`, `TLSRoute`, `ReferenceGrant`… |
| **Who owns what** | One object holds hosts, paths, TLS and controller settings, so one team edits it all | Split by role: infrastructure/cluster operators own `GatewayClass` and `Gateway` (ports, hostnames, certificates), app developers own their `HTTPRoute` |
| **Features beyond host + path** | Not in the API. Each controller invented **annotations** (`nginx.ingress.kubernetes.io/...`, `traefik.ingress.kubernetes.io/...`) | Typed fields: header/query/method matches, **redirects**, **rewrites**, header changes, **weighted traffic splitting**, request mirroring |
| **Portability** | Annotations don't move between controllers, so switching controller means rewriting them | The same YAML works on any conformant controller (the project publishes conformance tests) |
| **Protocols** | HTTP(S) only | HTTP, gRPC, TLS passthrough, and TCP/UDP (the latter in the experimental channel) |
| **TLS** | A `tls:` block in each Ingress | A property of the **Gateway listener**: operators control certificates, apps just attach routes |
| **Sharing one entrance** | Each app has its own Ingress; they merge inside the controller | One `Gateway` can serve routes from **many namespaces**, controlled by `allowedRoutes` |
| **Cross-namespace backends** | Not possible: the backend Service must be in the Ingress's namespace | Possible with a `ReferenceGrant` in the target namespace |
| **Status/debugging** | Minimal (`ADDRESS`) | Conditions on every object: `Accepted`, `Programmed`, `ResolvedRefs`, per listener and per route |
| **Status of the API** | Stable and still supported, but **feature-frozen**: new capabilities are going to Gateway API | GA for the core HTTP features, actively developed |
| **cert-manager** | Works out of the box (annotation on the Ingress) | Works, but must be switched on (`enableGatewayAPI`) and uses a `gatewayHTTPRoute` solver |

The same intent, side by side:

```yaml
# Ingress: host, path and TLS in one object
spec:
  ingressClassName: traefik
  tls: [{ hosts: [crud.example.com], secretName: crud-tls }]
  rules:
    - host: crud.example.com
      http: { paths: [{ path: /, pathType: Prefix, backend: { service: { name: crud-app, port: { number: 80 } } } }] }
```

```yaml
# Gateway API: the Gateway (operators) owns ports, hostname and certificate ...
kind: Gateway
spec:
  gatewayClassName: traefik
  listeners:
    - { name: https, protocol: HTTPS, port: 8443, hostname: crud.example.com,
        tls: { mode: Terminate, certificateRefs: [{ name: crud-tls }] } }
---
# ... and the HTTPRoute (developers) owns the routing
kind: HTTPRoute
spec:
  parentRefs: [{ name: web, sectionName: https }]
  hostnames: [crud.example.com]
  rules:
    - backendRefs: [{ name: crud-app, port: 80 }]
```

And the kind of thing only Gateway API can say **without annotations**, a 90/10 canary split (illustration, not part of this deployment):

```yaml
rules:
  - backendRefs:
      - { name: crud-app,    port: 80, weight: 90 }
      - { name: crud-app-v2, port: 80, weight: 10 }
```

### 8.2 Which should you use?

- **Gateway API** for anything new, anything with more than one app or team, or when you need redirects, rewrites or traffic splitting without annotations. It is where the ecosystem is moving: for example the widely used **ingress-nginx** controller was retired in March 2026, and the Kubernetes project released **Ingress2Gateway 1.0** to help people move.
- **Ingress** is still fine for **one simple app** on a controller you already run and understand, or when a tool you depend on only speaks Ingress. It is not going away, it just isn't growing.
- You don't have to choose forever: in k3s's Traefik **both providers can run at the same time**, which is what makes the migration in §9 smooth.

---

## 9. Migrate from Ingress to Gateway API

Starting point: the app from §7 is live at `https://crud.YOUR_DOMAIN` through an **Ingress** with a Let's Encrypt certificate. Goal: the same site served by a **Gateway + HTTPRoute**, without a long outage.

Traefik can run its **Ingress provider and its Gateway provider side by side**, so we don't switch controllers: we add a second entrance, test it, and then move the real hostname over.

### 9.1 The plan

| Phase | What happens | Users notice |
|---|---|---|
| **A** (done in §7) | Ingress live on `crud.YOUR_DOMAIN`, certificate from the Ingress issuers | Nothing |
| **B** | Turn on the Gateway provider in Traefik and the Gateway support in cert-manager (§9.2, §9.3) | Traefik restarts (a few seconds) |
| **C** | Create a Gateway + HTTPRoute for a **test hostname** `crud-gw.YOUR_DOMAIN`, with its own certificate, and test it (§9.4) | Nothing: the old hostname is untouched |
| **D** | **Cut over**: delete the Ingress, point the Gateway at `crud.YOUR_DOMAIN` (§9.5) | Seconds, at most a certificate re-issue behind the scenes |
| **E** | Clean up the old issuers and files (§9.6) | Nothing |

**Why a test hostname?** If an Ingress and a Gateway both claim `crud.YOUR_DOMAIN` on the same Traefik entrypoints, which one answers is not something to rely on. A separate name lets you test the new path for real while the old one keeps serving.

### 9.2 Phase B: turn on the Gateway API in Traefik

**Step 0: a DNS record for the test host.** Create an **A record** `crud-gw.YOUR_DOMAIN` → `MASTER_PUB`. Check: `dig +short crud-gw.YOUR_DOMAIN`.

**Step 1: are the Gateway API CRDs installed?** Gateway, HTTPRoute and friends are custom resources, so their definitions (CRDs) must exist. Recent k3s installs them together with Traefik. Check:

```bash
kubectl get crd gateways.gateway.networking.k8s.io httproutes.gateway.networking.k8s.io
```

If it says `NotFound`, install the standard set (v1.4.0 is the version your earlier guide used for Traefik; check Traefik's docs for the current compatible one):

```bash
kubectl apply -f https://github.com/kubernetes-sigs/gateway-api/releases/download/v1.4.0/standard-install.yaml
```

**Step 2: switch the Gateway API provider on in Traefik.** k3s manages Traefik with Helm. You change its settings with a `HelmChartConfig` (never by editing its files). Only the Gateway provider is added; the Ingress provider stays on.

**`k8s/gateway/05-traefik-gateway.yaml`**

```yaml
# Switches on the Gateway API provider of the Traefik that k3s already runs.
# The Ingress provider stays on, so existing Ingresses keep working.
apiVersion: helm.cattle.io/v1
kind: HelmChartConfig
metadata:
  name: traefik
  namespace: kube-system
spec:
  valuesContent: |-
    providers:
      kubernetesGateway:
        enabled: true
```

```bash
kubectl apply -f k8s/gateway/05-traefik-gateway.yaml
kubectl -n kube-system rollout status deployment/traefik     # Traefik restarts with the new setting
kubectl get gatewayclass                                      # traefik   traefik.io/gateway-controller   True
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness    # the Ingress keeps working
```

`ACCEPTED True` on the `traefik` GatewayClass means Traefik is now watching for Gateways.

**Step 3: find the ports Traefik listens on.** A Gateway's listener ports must match Traefik's *entrypoints*, which are **internal** ports (not 80/443; the Service maps 80→8000 and 443→8443):

```bash
kubectl -n kube-system get deployment traefik -o yaml | grep -i entrypoints
# expect:  --entryPoints.web.address=:8000/tcp   and   --entryPoints.websecure.address=:8443/tcp
```

The YAML below uses `8000` and `8443`. If your output shows different numbers, use those.

### 9.3 Phase B: teach cert-manager about Gateways

In §7.6 cert-manager was installed **without** Gateway support. Turn it on (the Gateway API CRDs from Step 1 must exist first), and restart cert-manager so it picks the setting up:

```bash
helm upgrade cert-manager jetstack/cert-manager \
  --namespace cert-manager --version v1.21.3 \
  --reuse-values \
  --set config.apiVersion=controller.config.cert-manager.io/v1alpha1 \
  --set config.kind=ControllerConfiguration \
  --set config.enableGatewayAPI=true
kubectl -n cert-manager rollout status deployment/cert-manager
```

Then add **new issuers** whose HTTP-01 challenge is answered through the Gateway's `http` listener (a temporary `HTTPRoute`) instead of a temporary Ingress. They have different names (`letsencrypt-gw-…`), so the Ingress issuers keep working during the migration.

**`k8s/gateway/40-issuers.yaml`**

```yaml
# Same two Let's Encrypt accounts, but the HTTP-01 challenge is answered through the Gateway's "http" listener.
# Different names from the Ingress issuers, so both can exist while you migrate.
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-gw-staging
spec:
  acme:
    server: https://acme-staging-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-gw-staging-account
    solvers:
      - http01:
          gatewayHTTPRoute:
            parentRefs:
              - kind: Gateway
                name: web
                namespace: crud
                sectionName: http
---
apiVersion: cert-manager.io/v1
kind: ClusterIssuer
metadata:
  name: letsencrypt-gw-prod
spec:
  acme:
    server: https://acme-v02.api.letsencrypt.org/directory
    email: YOUR_EMAIL
    privateKeySecretRef:
      name: letsencrypt-gw-prod-account
    solvers:
      - http01:
          gatewayHTTPRoute:
            parentRefs:
              - kind: Gateway
                name: web
                namespace: crud
                sectionName: http
```

```bash
sed -i 's#YOUR_EMAIL#<you@example.com>#' k8s/gateway/40-issuers.yaml
kubectl apply -f k8s/gateway/40-issuers.yaml
```

### 9.4 Phase C: a Gateway on a test hostname

This is the Gateway + HTTPRoute for **`crud-gw.YOUR_DOMAIN`**, next to the live Ingress. It points at the **same Service** (`crud-app`), so there is nothing new to deploy.

**`k8s/gateway/50-gateway-test.yaml`**

```yaml
# STEP 2 of the migration: a second entrance on a TEST hostname, next to the live Ingress.
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: web
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-gw-prod
spec:
  gatewayClassName: traefik
  listeners:
    - name: http                      # plain HTTP: also used by Let's Encrypt to verify the domain
      protocol: HTTP
      port: 8000                      # = Traefik's "web" entrypoint (public port 80)
      allowedRoutes: { namespaces: { from: Same } }
    - name: https
      protocol: HTTPS
      port: 8443                      # = Traefik's "websecure" entrypoint (public port 443)
      hostname: crud-gw.YOUR_DOMAIN
      tls:
        mode: Terminate               # Traefik decrypts; the app itself stays plain HTTP
        certificateRefs:
          - name: crud-gw-tls         # Secret that cert-manager creates and renews
      allowedRoutes: { namespaces: { from: Same } }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: crud-app
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: https              # attach to the HTTPS listener
  hostnames: ["crud-gw.YOUR_DOMAIN"]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: crud-app              # the same Service the Ingress uses
          port: 80
```

| Field | Meaning |
|---|---|
| `gatewayClassName: traefik` | Handled by Traefik |
| annotation `cert-manager.io/cluster-issuer` | cert-manager creates a certificate for the HTTPS listener (this one uses the **prod** gateway issuer directly, because you already proved the Let's Encrypt chain in §7.6) |
| `listeners[].port` | The Traefik entrypoint port (§9.2 Step 3) |
| `tls.mode: Terminate` | HTTPS ends at the Gateway |
| `certificateRefs` | The TLS Secret. Until cert-manager creates it, the HTTPS listener reports "invalid certificate": that is expected |
| `allowedRoutes … from: Same` | Only routes in the **same namespace** may attach |
| `parentRefs` + `sectionName` | Which Gateway and which listener this route belongs to |
| `backendRefs` | The Service and its port (80, not the container's 8080) |

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/gateway/50-gateway-test.yaml        # macOS: sed -i '' ...
kubectl apply -f k8s/gateway/50-gateway-test.yaml
kubectl -n crud get gateway,httproute,certificate
kubectl -n crud get certificate -w               # crud-gw-tls READY turns True after ~1 minute
```

Both entrances now work at the same time:

```bash
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness          # through the Ingress   -> 200
curl -I https://crud-gw.YOUR_DOMAIN/actuator/health/readiness       # through the Gateway   -> 200
```

Run the register/login/items requests from §1 against `crud-gw.YOUR_DOMAIN` too. Don't continue until it works.

### 9.5 Phase D: cut over

The same Gateway (`web`) and route (`crud-app`) are reused: the new file only changes the hostname to `crud.YOUR_DOMAIN` and the certificate Secret to `crud-tls`, **the Secret that already holds a valid certificate for that name**.

**`k8s/gateway/60-gateway.yaml`**

```yaml
# STEP 3 of the migration (cut-over) and the final state: the Gateway now serves the real hostname.
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: web
  namespace: crud
  annotations:
    cert-manager.io/cluster-issuer: letsencrypt-gw-prod
spec:
  gatewayClassName: traefik
  listeners:
    - name: http                      # plain HTTP: also used by Let's Encrypt to verify the domain
      protocol: HTTP
      port: 8000                      # = Traefik's "web" entrypoint (public port 80)
      allowedRoutes: { namespaces: { from: Same } }
    - name: https
      protocol: HTTPS
      port: 8443                      # = Traefik's "websecure" entrypoint (public port 443)
      hostname: crud.YOUR_DOMAIN
      tls:
        mode: Terminate               # Traefik decrypts; the app itself stays plain HTTP
        certificateRefs:
          - name: crud-tls            # Secret that cert-manager creates and renews
      allowedRoutes: { namespaces: { from: Same } }
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: crud-app
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: https              # attach to the HTTPS listener
  hostnames: ["crud.YOUR_DOMAIN"]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: crud-app              # the same Service the Ingress uses
          port: 80
```

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/gateway/60-gateway.yaml

# 1. Remove the Ingress. cert-manager's Certificate "crud-tls" belongs to it and goes with it; the TLS Secret stays.
kubectl -n crud delete ingress crud-app
kubectl -n crud wait --for=delete certificate/crud-tls --timeout=60s

# 2. Point the Gateway at the real hostname
kubectl apply -f k8s/gateway/60-gateway.yaml
kubectl -n crud get gateway,httproute,certificate

# 3. Check
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness          # 200, served by the Gateway now

# 4. Remove the test certificate
kubectl -n crud delete certificate crud-gw-tls --ignore-not-found
kubectl -n crud delete secret crud-gw-tls --ignore-not-found
```

What to expect: the Ingress is gone and the route is on the Gateway within seconds, because the old certificate Secret is still there and the Gateway listener now references it. cert-manager creates a new `Certificate` for the listener; if it decides the existing Secret doesn't match (for example because a different issuer is named), it requests a new certificate (about a minute) and **keeps serving the old one until the new one is ready**. If you can't accept even that risk, do the cut-over in a quiet period and keep a terminal on `kubectl -n crud get certificate -w`.

> The `crud-gw.YOUR_DOMAIN` DNS record is no longer needed. Delete it when you like.

### 9.6 Phase E: clean up

```bash
kubectl -n crud get certificate crud-tls -o jsonpath='{.spec.issuerRef.name}{"\n"}'   # letsencrypt-gw-prod
kubectl delete -f k8s/ingress/40-issuers.yaml        # the Ingress issuers are no longer used
```

- In your repository, **delete `k8s/ingress/50-ingress.yaml` and `k8s/ingress/40-issuers.yaml`** (or keep them in an `archive/` folder) so nobody applies them again.
- **Renewals** now go through the Gateway: cert-manager renews the certificate about 30 days before expiry, using the `http` listener on port 80. **Keep the `http` listener and port 80 open.**
- **Optional: redirect HTTP → HTTPS**, only *after* the certificate is `READY`, so it can't get in the way of validation:

**`k8s/optional/70-http-to-https.yaml`**

```yaml
# Gateway flavour. Apply this only AFTER the certificate is READY.
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: http-to-https
  namespace: crud
spec:
  parentRefs:
    - name: web
      sectionName: http
  hostnames: ["crud.YOUR_DOMAIN"]
  rules:
    - filters:
        - type: RequestRedirect
          requestRedirect:
            scheme: https
```

```bash
sed -i 's#YOUR_DOMAIN#<example.com>#' k8s/optional/70-http-to-https.yaml
kubectl apply -f k8s/optional/70-http-to-https.yaml
```

### 9.7 Rolling back

If the Gateway misbehaves after the cut-over, put the Ingress back:

```bash
kubectl delete -f k8s/gateway/60-gateway.yaml
sed -i 's#cluster-issuer: letsencrypt-staging#cluster-issuer: letsencrypt-prod#' k8s/ingress/50-ingress.yaml
kubectl apply -f k8s/ingress/40-issuers.yaml -f k8s/ingress/50-ingress.yaml   # (if you already deleted the Ingress issuers)
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness
```

Before phase D, rolling back is just `kubectl delete -f k8s/gateway/50-gateway-test.yaml`: nothing else changed.

### 9.8 Bigger migrations: Ingress2Gateway

This guide has one Ingress, so writing the Gateway by hand is quicker than learning a tool. If you have **many Ingresses with controller-specific annotations**, look at **Ingress2Gateway** (a Kubernetes project, 1.0 released in March 2026). It reads your Ingress objects and generates Gateway API YAML, and reports annotations it cannot translate. Treat its output as a draft and run the same side-by-side test as above. (I did not run it for this guide.)

---
## 10. Helm: package the deployment as a chart

In §7 you applied four YAML files and edited domain names with `sed`. **Helm** is Kubernetes' package manager: it bundles those files into a **chart** with a few **values** you can change, and installs it as a named **release** that you can upgrade and roll back with one command.

### 10.1 The vocabulary

| Term | Meaning |
|---|---|
| **Chart** | A folder: YAML **templates** + default **values** + metadata. Like a package |
| **Values** | The settings of a chart (`values.yaml`, `-f myfile.yaml`, `--set key=value`). They fill in the templates |
| **Release** | One installation of a chart in a cluster, with a name (`crud-app`). Install the same chart twice with different names to get two copies |
| **Revision** | A numbered version of a release. Every `install`/`upgrade`/`rollback` makes a new one, so you can go back |
| **Repository** | A place that serves charts (we used `jetstack` for cert-manager) |

Helm stores each release's state as a **Secret** in the release's namespace (`sh.helm.release.v1.crud-app.v1`), so the history lives in the cluster itself.

### 10.2 How templating works

A template is a normal Kubernetes YAML file with `{{ ... }}` holes that Helm fills in with Go's template language:

| You write | Result |
|---|---|
| `{{ .Values.host }}` | The value `host` from `values.yaml` / `--set` |
| `{{ .Release.Name }}`, `{{ .Release.Namespace }}` | The release's name and namespace |
| `{{ .Chart.AppVersion }}` | A field of `Chart.yaml` |
| `{{- if eq .Values.exposure.type "ingress" }} … {{- end }}` | Include this block only when the condition is true (this is how one chart makes an Ingress **or** a Gateway) |
| `{{ include "crud.labels" . \| nindent 4 }}` | Paste a named snippet (from `_helpers.tpl`) indented by 4 spaces |
| `{{ toYaml .Values.resources \| nindent 12 }}` | Turn a whole values block into YAML |
| `{{ required "message" .Values.existingSecret }}` | Stop with that message if the value is empty |
| `{{ ternary "https" "http" .Values.tls.enabled }}` | `https` if true, else `http` |

`{{-` removes the blank space before the tag, which keeps the YAML tidy. You can always **look at the result** with `helm template`.

### 10.3 The chart

```
helm/crud-app/
├── Chart.yaml            name, chart version, app version
├── values.yaml           every setting and its default
└── templates/
    ├── _helpers.tpl      shared names and labels
    ├── deployment.yaml   the API
    ├── service.yaml      ClusterIP Service in front of it
    ├── hpa.yaml          autoscaling (if autoscaling.enabled)
    ├── postgres.yaml     headless Service + StatefulSet (if postgres.enabled)
    ├── issuer.yaml       Let's Encrypt Issuer (or ClusterIssuer): staging + prod, if issuer.create
    ├── ingress.yaml      only if exposure.type = ingress
    ├── gateway.yaml      only if exposure.type = gateway (Gateway + HTTPRoute, + optional redirect)
    ├── NOTES.txt         what Helm prints after install
    └── tests/test-health.yaml    `helm test`: fetches the readiness endpoint through the Service
```

(`helm create crud-app` generates a bigger scaffold; this one is written by hand and kept small.)

**The Secrets are not part of the chart.** The chart only references them (`existingSecret: app-secret`, `postgres.existingSecret: db-secret`), and you create them with `kubectl` exactly as in §7.1. Values files are meant to be committed to Git; secrets must never be in them. The **Let's Encrypt issuer**, on the other hand, *is* created by the chart (`issuer.create`, template `issuer.yaml`). By default it is a namespaced `Issuer`, so each release owns its own. cert-manager itself (the controller and its CRDs) is still installed once per cluster (§7.6). §10.7 explains the whole certificate flow.

**`helm/crud-app/Chart.yaml`**

```yaml
apiVersion: v2
name: crud-app
description: Spring Boot CRUD API (Spring Security JWT + JPA/Hibernate) with PostgreSQL, exposed by an Ingress or a Gateway API route
type: application
version: 0.1.0          # version of the CHART (bump when templates change)
appVersion: "1.0"       # version of the APP (the image tag, informational)
```

**`helm/crud-app/values.yaml`**

```yaml
# ---- the app --------------------------------------------------------------------------------
image:
  repository: youruser/crud-app
  tag: "1.0"
  pullPolicy: IfNotPresent
replicaCount: 2                   # ignored when autoscaling.enabled is true
containerPort: 8080
# Name of a Secret you create with `kubectl create secret`
# (JWT_SECRET, SPRING_DATASOURCE_URL/USERNAME/PASSWORD). Never put secrets in values.
existingSecret: app-secret
resources:
  requests: { cpu: 250m, memory: 384Mi }
  limits:   { cpu: 1000m, memory: 512Mi }
autoscaling:
  enabled: true
  minReplicas: 2
  maxReplicas: 4
  targetCPUUtilizationPercentage: 60

# ---- PostgreSQL (one pod, fine for learning; use a managed database for real data) --------------
postgres:
  enabled: true
  image: postgres:17-alpine
  existingSecret: db-secret       # POSTGRES_USER, POSTGRES_PASSWORD, POSTGRES_DB (created with kubectl)
  storage: 2Gi
  storageClassName: local-path
  resources:
    requests: { cpu: 100m, memory: 256Mi }
    limits:   { memory: 512Mi }

# ---- how the world reaches the app ---------------------------------------------------------------
exposure:
  type: ingress                   # ingress | gateway | none
host: crud.example.com            # set with --set host=...
tls:
  enabled: true
  secretName: crud-tls
  clusterIssuer: ""               # ONLY when issuer.create=false: the name of an issuer that already exists (§7.6)

# ---- Let's Encrypt issuer, created by this chart (needs cert-manager installed first, §7.6 step 1) ------
issuer:
  create: true                    # false = use an issuer you made yourself (set tls.clusterIssuer)
  kind: Issuer                    # Issuer (namespaced, one per release, recommended) | ClusterIssuer (cluster-wide)
  name: letsencrypt               # the chart creates <name>-staging and <name>-prod
  email: ""                       # REQUIRED when create=true: Let's Encrypt account / expiry notices
  environment: staging            # which one the Ingress/Gateway uses: staging (test) | prod (real). Start with staging
ingress:
  className: traefik              # also used by the chart's Let's Encrypt solver (issuer.yaml)
gateway:
  name: web                      # must match the Gateway name in the issuer's solver (k8s/gateway/40-issuers.yaml)
  httpPort: 8000                  # Traefik's internal "web" entrypoint
  httpsPort: 8443                 # Traefik's internal "websecure" entrypoint
  redirectHttpToHttps: false      # turn on only AFTER the certificate is Ready
```

**`helm/crud-app/templates/_helpers.tpl`**

```
{{/* The release name is used as the base name of every object: `helm install crud-app ...` gives Deployment "crud-app". */}}
{{- define "crud.name" -}}
{{- .Release.Name | trunc 53 | trimSuffix "-" -}}
{{- end -}}

{{/* Labels put on everything we create */}}
{{- define "crud.labels" -}}
app.kubernetes.io/name: {{ include "crud.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
helm.sh/chart: {{ .Chart.Name }}-{{ .Chart.Version }}
{{- end -}}

{{/* Labels that decide which pods a Service / Deployment selects. Must never change after install. */}}
{{- define "crud.selector" -}}
app: {{ include "crud.name" . }}
{{- end -}}

{{/* Name of the issuer the Ingress/Gateway asks for: the one this chart creates, or an existing one */}}
{{- define "crud.issuerName" -}}
{{- if .Values.issuer.create -}}
{{- printf "%s-%s" .Values.issuer.name .Values.issuer.environment -}}
{{- else -}}
{{- required "tls.clusterIssuer is required when issuer.create=false" .Values.tls.clusterIssuer -}}
{{- end -}}
{{- end -}}

{{/* cert-manager annotation key: a namespaced Issuer and a ClusterIssuer use different keys */}}
{{- define "crud.issuerAnnotation" -}}
{{- if eq .Values.issuer.kind "Issuer" -}}cert-manager.io/issuer{{- else -}}cert-manager.io/cluster-issuer{{- end -}}
{{- end -}}
```

**`helm/crud-app/templates/deployment.yaml`**

```yaml
apiVersion: apps/v1
kind: Deployment
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  {{- if not .Values.autoscaling.enabled }}
  replicas: {{ .Values.replicaCount }}
  {{- end }}
  selector:
    matchLabels:
      {{- include "crud.selector" . | nindent 6 }}
  template:
    metadata:
      labels:
        {{- include "crud.selector" . | nindent 8 }}
    spec:
      containers:
        - name: api
          image: "{{ .Values.image.repository }}:{{ .Values.image.tag }}"
          imagePullPolicy: {{ .Values.image.pullPolicy }}
          ports:
            - containerPort: {{ .Values.containerPort }}
          envFrom:
            - secretRef:
                name: {{ required "existingSecret is required: create it with kubectl first" .Values.existingSecret }}
          resources:
            {{- toYaml .Values.resources | nindent 12 }}
          startupProbe:
            httpGet: { path: /actuator/health/liveness, port: {{ .Values.containerPort }} }
            periodSeconds: 5
            failureThreshold: 36
          readinessProbe:
            httpGet: { path: /actuator/health/readiness, port: {{ .Values.containerPort }} }
            periodSeconds: 10
          livenessProbe:
            httpGet: { path: /actuator/health/liveness, port: {{ .Values.containerPort }} }
            periodSeconds: 10
```

**`helm/crud-app/templates/service.yaml`**

```yaml
apiVersion: v1
kind: Service
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  selector:
    {{- include "crud.selector" . | nindent 4 }}
  ports:
    - port: 80
      targetPort: {{ .Values.containerPort }}
```

**`helm/crud-app/templates/hpa.yaml`**

```yaml
{{- if .Values.autoscaling.enabled }}
apiVersion: autoscaling/v2
kind: HorizontalPodAutoscaler
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  scaleTargetRef:
    apiVersion: apps/v1
    kind: Deployment
    name: {{ include "crud.name" . }}
  minReplicas: {{ .Values.autoscaling.minReplicas }}
  maxReplicas: {{ .Values.autoscaling.maxReplicas }}
  metrics:
    - type: Resource
      resource:
        name: cpu
        target:
          type: Utilization
          averageUtilization: {{ .Values.autoscaling.targetCPUUtilizationPercentage }}
{{- end }}
```

**`helm/crud-app/templates/postgres.yaml`**

```yaml
{{- if .Values.postgres.enabled }}
{{- /* Fixed name "postgres" on purpose: the SPRING_DATASOURCE_URL in your Secret points at postgres-0.postgres.<namespace>.svc */}}
apiVersion: v1
kind: Service
metadata:
  name: postgres
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  clusterIP: None
  selector:
    app: {{ include "crud.name" . }}-postgres
  ports:
    - port: 5432
---
apiVersion: apps/v1
kind: StatefulSet
metadata:
  name: postgres
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  serviceName: postgres
  replicas: 1
  selector:
    matchLabels:
      app: {{ include "crud.name" . }}-postgres
  template:
    metadata:
      labels:
        app: {{ include "crud.name" . }}-postgres
    spec:
      containers:
        - name: postgres
          image: {{ .Values.postgres.image }}
          ports:
            - containerPort: 5432
          envFrom:
            - secretRef:
                name: {{ required "postgres.existingSecret is required: create it with kubectl first" .Values.postgres.existingSecret }}
          env:
            - name: PGDATA
              value: /var/lib/postgresql/data/pgdata
          volumeMounts:
            - name: data
              mountPath: /var/lib/postgresql/data
          readinessProbe:
            exec:
              command: ["sh", "-c", "pg_isready -U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\""]
            initialDelaySeconds: 5
            periodSeconds: 5
          resources:
            {{- toYaml .Values.postgres.resources | nindent 12 }}
  volumeClaimTemplates:
    - metadata:
        name: data
      spec:
        accessModes: ["ReadWriteOnce"]
        storageClassName: {{ .Values.postgres.storageClassName }}
        resources:
          requests:
            storage: {{ .Values.postgres.storage }}
{{- end }}
```

**`helm/crud-app/templates/issuer.yaml`** (the Let's Encrypt issuer)

```yaml
{{- if and .Values.issuer.create .Values.tls.enabled (ne .Values.exposure.type "none") }}
{{- $root := . }}
{{- /* Two ACME accounts: staging (browsers don't trust it, no strict limits) and prod (the real certificate). */}}
{{- range $env, $server := dict "staging" "https://acme-staging-v02.api.letsencrypt.org/directory" "prod" "https://acme-v02.api.letsencrypt.org/directory" }}
---
apiVersion: cert-manager.io/v1
kind: {{ $root.Values.issuer.kind }}
metadata:
  name: {{ printf "%s-%s" $root.Values.issuer.name $env }}
  {{- if eq $root.Values.issuer.kind "Issuer" }}
  namespace: {{ $root.Release.Namespace }}
  {{- end }}
  labels:
    {{- include "crud.labels" $root | nindent 4 }}
spec:
  acme:
    server: {{ $server }}
    email: {{ required "issuer.email is required when issuer.create=true (the Let's Encrypt account email)" $root.Values.issuer.email | quote }}
    privateKeySecretRef:
      name: {{ printf "%s-%s-account" $root.Values.issuer.name $env }}
    solvers:
      - http01:
          {{- if eq $root.Values.exposure.type "gateway" }}
          gatewayHTTPRoute:
            parentRefs:
              - kind: Gateway
                name: {{ $root.Values.gateway.name }}
                namespace: {{ $root.Release.Namespace }}
                sectionName: http
          {{- else }}
          ingress:
            ingressClassName: {{ $root.Values.ingress.className }}
          {{- end }}
{{- end }}
{{- end }}
```

**`helm/crud-app/templates/ingress.yaml`**

```yaml
{{- if eq .Values.exposure.type "ingress" }}
apiVersion: networking.k8s.io/v1
kind: Ingress
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  {{- if .Values.tls.enabled }}
  annotations:
    {{ include "crud.issuerAnnotation" . }}: {{ include "crud.issuerName" . }}
  {{- end }}
spec:
  ingressClassName: {{ .Values.ingress.className }}
  {{- if .Values.tls.enabled }}
  tls:
    - hosts: [{{ .Values.host | quote }}]
      secretName: {{ .Values.tls.secretName }}
  {{- end }}
  rules:
    - host: {{ .Values.host | quote }}
      http:
        paths:
          - path: /
            pathType: Prefix
            backend:
              service:
                name: {{ include "crud.name" . }}
                port:
                  number: 80
{{- end }}
```

**`helm/crud-app/templates/gateway.yaml`**

```yaml
{{- if eq .Values.exposure.type "gateway" }}
apiVersion: gateway.networking.k8s.io/v1
kind: Gateway
metadata:
  name: {{ .Values.gateway.name }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  {{- if .Values.tls.enabled }}
  annotations:
    {{ include "crud.issuerAnnotation" . }}: {{ include "crud.issuerName" . }}
  {{- end }}
spec:
  gatewayClassName: traefik
  listeners:
    - name: http
      protocol: HTTP
      port: {{ .Values.gateway.httpPort }}
      allowedRoutes: { namespaces: { from: Same } }
    {{- if .Values.tls.enabled }}
    - name: https
      protocol: HTTPS
      port: {{ .Values.gateway.httpsPort }}
      hostname: {{ .Values.host | quote }}
      tls:
        mode: Terminate
        certificateRefs:
          - name: {{ .Values.tls.secretName }}
      allowedRoutes: { namespaces: { from: Same } }
    {{- end }}
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: {{ include "crud.name" . }}
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  parentRefs:
    - name: {{ .Values.gateway.name }}
      sectionName: {{ ternary "https" "http" .Values.tls.enabled }}
  hostnames: [{{ .Values.host | quote }}]
  rules:
    - matches:
        - path: { type: PathPrefix, value: / }
      backendRefs:
        - name: {{ include "crud.name" . }}
          port: 80
{{- if and .Values.tls.enabled .Values.gateway.redirectHttpToHttps }}
---
apiVersion: gateway.networking.k8s.io/v1
kind: HTTPRoute
metadata:
  name: {{ include "crud.name" . }}-http-to-https
  labels:
    {{- include "crud.labels" . | nindent 4 }}
spec:
  parentRefs:
    - name: {{ .Values.gateway.name }}
      sectionName: http
  hostnames: [{{ .Values.host | quote }}]
  rules:
    - filters:
        - type: RequestRedirect
          requestRedirect:
            scheme: https
{{- end }}
{{- end }}
```

**`helm/crud-app/templates/tests/test-health.yaml`**

```yaml
# `helm test <release>` runs this pod once: it must be able to fetch the readiness endpoint through the Service.
# (Readiness includes the database, so this also proves the app can reach Postgres.)
apiVersion: v1
kind: Pod
metadata:
  name: {{ include "crud.name" . }}-test
  labels:
    {{- include "crud.labels" . | nindent 4 }}
  annotations:
    "helm.sh/hook": test
spec:
  restartPolicy: Never
  containers:
    - name: wget
      image: busybox:1.37
      command: ["wget", "-qO-", "http://{{ include "crud.name" . }}/actuator/health/readiness"]
```

**`helm/crud-app/templates/NOTES.txt`**

```
{{ include "crud.name" . }} is installed in namespace {{ .Release.Namespace }}.

{{- if ne .Values.exposure.type "none" }}
Exposed as: {{ .Values.exposure.type }} -> {{ if .Values.tls.enabled }}https{{ else }}http{{ end }}://{{ .Values.host }}
{{- if .Values.tls.enabled }}
Certificate status:   kubectl -n {{ .Release.Namespace }} get certificate -w
{{- end }}
{{- else }}
Not exposed. Try it with:  kubectl -n {{ .Release.Namespace }} port-forward svc/{{ include "crud.name" . }} 8080:80
{{- end }}
Run the built-in check:   helm test {{ .Release.Name }} -n {{ .Release.Namespace }}
```

Points worth noticing:

- `replicas` is left out of the Deployment when the HPA is on, so a `helm upgrade` doesn't reset the number of pods the autoscaler chose.
- `selector` labels (`app: <release>`) are separate from the descriptive labels, because a Deployment's selector **can never change** after the first install.
- Postgres's objects are named `postgres` on purpose: the `SPRING_DATASOURCE_URL` in your Secret points at `postgres-0.postgres.<namespace>.svc.cluster.local`. Set `postgres.enabled=false` to use a managed database instead (then put its JDBC URL, user and password in `app-secret`).
- The Gateway's name defaults to `web`. If you use the plain-YAML issuers of §9.3 (`issuer.create=false`) they point at a Gateway called `web` in namespace `crud`, so keep the name in sync.
- The chart creates the **issuer** (`issuer.yaml`) but **never a `Certificate`**. It annotates the Ingress (or Gateway) and cert-manager creates the certificate: see §10.7.
- The issuer's HTTP-01 solver follows `exposure.type` by itself: a temporary Ingress with class `ingress.className` for an Ingress, a temporary `HTTPRoute` on the `http` listener of the Gateway `gateway.name` for a Gateway. That is why §10.8 needs no separate set of Gateway issuers.

### 10.4 Install Helm and check the chart

```bash
# https://helm.sh/docs/intro/install/    (macOS: brew install helm)
helm version
helm lint helm/crud-app --strict --set host=crud.YOUR_DOMAIN     # catches mistakes in the chart
helm template crud-app helm/crud-app -n crud --set host=crud.YOUR_DOMAIN | less     # print the YAML that WOULD be applied
```

`helm template` renders locally, with no cluster involved. Compare it with the files in §7: it is the same YAML.

### 10.5 Deploy with Helm

**Prerequisites:** the cluster (§4), the pushed image (§2), **cert-manager** installed (§7.6 step 1; the chart creates the issuers itself, so skip steps 2–3 of §7.6), the DNS record, and the **two Secrets created with `kubectl`**:

```bash
kubectl apply -f k8s/00-namespace.yaml
# the Secrets: use the `kubectl create secret` commands from §7.1 (never a file)
kubectl -n crud get secret app-secret db-secret
```

Put the non-secret settings in a values file (safe to commit):

**`helm/values-prod.example.yaml`**

```yaml
# Only NON-secret settings live in a values file, so it is safe to keep in Git.
image:
  repository: youruser/crud-app
  tag: "1.0"
host: crud.example.com
exposure:
  type: ingress                  # change to "gateway" in section 10.8
issuer:
  email: you@example.com         # Let's Encrypt account email (required)
  environment: staging           # start with staging; switch to prod after it works (§10.7)
tls:
  secretName: crud-tls
```

```bash
cp helm/values-prod.example.yaml helm/values-prod.yaml      # then edit host, image...

helm install crud-app helm/crud-app -n crud -f helm/values-prod.yaml --wait --timeout 8m
helm test crud-app -n crud                                   # runs the readiness check pod
helm status crud-app -n crud
helm get values crud-app -n crud                             # the values this release was installed with
helm get manifest crud-app -n crud                           # the YAML Helm applied
kubectl -n crud get all,ingress,certificate
```

| Part | Meaning |
|---|---|
| `crud-app` | The **release name**. Objects are named after it (Deployment `crud-app`) |
| `helm/crud-app` | The chart folder |
| `-n crud` | The namespace |
| `-f file` / `--set a.b=c` | Values. `--set` wins over `-f`, which wins over `values.yaml` |
| `--wait --timeout 8m` | Don't report success until the pods are Ready. The JVM and the first database start are slow, so the timeout is longer than for the Node.js version |

> **Already deployed the plain YAML from §7?** Helm refuses to take over objects it didn't create (`exists and cannot be imported into the current release`). Remove them first: `kubectl delete -f k8s/ingress/50-ingress.yaml -f k8s/30-hpa.yaml -f k8s/20-app.yaml` and `kubectl -n crud delete statefulset postgres`. Deleting the StatefulSet keeps Postgres's volume (`data-postgres-0`), and the chart's StatefulSet has the same name, volume template and `PGDATA`, so it should re-attach to the same data. Back up first if the data matters (`kubectl -n crud exec postgres-0 -- pg_dump -U crud crudapp > backup.sql`). Or just try Helm in a fresh namespace.

### 10.6 Upgrade, roll back, uninstall

```bash
# change a value or the chart, then
helm upgrade crud-app helm/crud-app -n crud -f helm/values-prod.yaml --set image.tag=1.1 --atomic --timeout 8m
helm history crud-app -n crud                 # REVISION  STATUS  CHART  APP VERSION  DESCRIPTION
helm rollback crud-app 1 -n crud              # go back to revision 1 (this creates a new revision)
helm uninstall crud-app -n crud               # removes everything the release created
```

| Flag | Meaning |
|---|---|
| `--atomic` | If the upgrade fails or the pods never become Ready, **roll back automatically** (it implies `--wait`) |
| `--set image.tag=1.1` | A new image, with no YAML edited |

`helm uninstall` doesn't delete Postgres's volume (Kubernetes keeps volumes created from a StatefulSet's `volumeClaimTemplates`): `kubectl -n crud get pvc`. Delete it yourself when you truly want the data gone. The Secrets (created by you) are also left alone, and so is the TLS Secret (§10.7).

### 10.7 The Let's Encrypt issuer in the chart, and how the certificate is created with an Ingress

Two different things happen, and it helps to keep them apart:

| Who | Creates | From |
|---|---|---|
| **The chart** (`issuer.yaml`) | An **issuer**: "here is how to talk to Let's Encrypt, with this email, and answer the challenge like this" | `issuer.*` values |
| **The chart** (`ingress.yaml`) | An **Ingress** with an annotation naming that issuer and a `tls:` block naming the host and the Secret | `tls.*`, `host` |
| **cert-manager** | The **`Certificate`**, the order at Let's Encrypt, the challenge, and finally the **Secret** that holds the certificate | automatic |

So you give the chart an email, and you get a certificate. You never write a `Certificate` yourself.

**1. What the chart creates: the issuer**

With `issuer.create=true` (the default) and `tls.enabled=true`, `helm install` creates **two** issuers: `letsencrypt-staging` and `letsencrypt-prod` (`<issuer.name>-<env>`). `issuer.environment` decides which one the Ingress uses. Nothing is sent to Let's Encrypt until an Ingress asks for a certificate.

| Value | Meaning |
|---|---|
| `issuer.create` | `true`: the chart makes the issuers. `false`: you made one yourself (for example the ClusterIssuers of §7.6); then set `tls.clusterIssuer` to its name and `issuer.kind` to its kind |
| `issuer.email` | **Required.** Let's Encrypt registers an account with it and sends expiry warnings. The install stops with a clear message if it is empty |
| `issuer.environment` | `staging` first, `prod` once it works (see the switch below) |
| `issuer.kind` | `Issuer` or `ClusterIssuer` (next table) |
| `issuer.name` | Base name: the issuers are `<name>-staging` and `<name>-prod` |

| `issuer.kind` | Lives in | Good for | Watch out |
|---|---|---|---|
| **`Issuer`** (default) | The release's namespace only | A chart: each release owns its issuer, `helm uninstall` removes it, two releases never collide | Usable only by Certificates in that same namespace |
| **`ClusterIssuer`** | The whole cluster | One issuer shared by many apps | It is **not** namespaced, so a second release (or the §7.6 issuers with the same names) fails with `already exists`, and `helm uninstall` removes an issuer other apps may still use. Install it once outside the chart (§7.6) and use `issuer.create=false` instead |

**2. What happens after `helm install` with an Ingress, step by step**

```
helm install ──► Issuers  letsencrypt-staging / letsencrypt-prod   (solver: temporary Ingress, class "traefik")
             └─► Ingress "crud-app"  (annotation: cert-manager.io/issuer = letsencrypt-staging,
                                      tls: host crud.example.com → Secret "crud-tls")
        │
        ▼  cert-manager (its "ingress-shim") sees an Ingress with that annotation + tls block
Certificate "crud-tls"            created for you; owned by the Ingress; issuerRef = the issuer above
        ▼
CertificateRequest ──► Order ──► Challenge   (one challenge per hostname)
        ▼
cert-manager creates a temporary solver pod + a temporary Ingress that answers
http://crud.example.com/.well-known/acme-challenge/<token>
        ▼
Let's Encrypt fetches that URL on port 80 → domain proven → certificate signed
        ▼
Secret "crud-tls" (tls.crt + tls.key) is written ──► Traefik loads it ──► HTTPS works
        ▼
cert-manager renews it automatically about 30 days before it expires (Let's Encrypt certificates last 90 days)
```

(With `issuer.kind=ClusterIssuer` the annotation key is `cert-manager.io/cluster-issuer` instead. The chart picks the right key.)

Install it and watch:

```bash
helm install crud-app helm/crud-app -n crud -f helm/values-prod.yaml --wait --timeout 8m
kubectl -n crud get issuer                          # letsencrypt-staging / -prod: READY True once the account is registered
kubectl -n crud get ingress,certificate             # Certificate "crud-tls": READY False → True (about a minute)
kubectl -n crud get certificaterequest,order,challenge
kubectl -n crud describe certificate crud-tls       # events say what it is waiting for
kubectl -n crud get secret crud-tls                 # exists once issued (type kubernetes.io/tls)
```

To read the issuer YAML the chart will apply, without installing:

```bash
helm template crud-app helm/crud-app -n crud --set host=crud.example.com --set issuer.email=you@example.com | grep -B1 -A24 'kind: Issuer'
```

**3. What must already exist.** The chart does not create these:

| Prerequisite | Why | How to check |
|---|---|---|
| **cert-manager installed, including its CRDs** | The chart's `Issuer` is a cert-manager type. Without the CRDs `helm install` stops with `no matches for kind "Issuer" in version "cert-manager.io/v1"` | `kubectl -n cert-manager get pods`; `kubectl get crd issuers.cert-manager.io` |
| **`issuer.email` set** | Let's Encrypt account | the `required` message at install time |
| **DNS A record** for `host` → your server's public IP | Let's Encrypt connects to that name | `dig +short crud.example.com` |
| **Port 80 reachable from the internet** | The HTTP-01 challenge uses plain HTTP, even though the site is HTTPS | firewall (§4.2) |
| `tls.enabled=true` | With `false` the chart creates **no issuer**, no annotation and no `tls:` block, so no certificate is requested and the site is plain HTTP | `helm get values crud-app -n crud` |

**4. Staging → production.** Always start with `staging`: production has strict rate limits for repeated failures, and a staging certificate proves the whole chain. When `READY` is `True` for the staging certificate:

```bash
helm upgrade crud-app helm/crud-app -n crud -f helm/values-prod.yaml --set issuer.environment=prod --atomic --timeout 8m
kubectl -n crud delete secret crud-tls                  # forces a new certificate from the production issuer
kubectl -n crud get certificate -w
curl -I https://crud.example.com/actuator/health/readiness     # 200, and no certificate warning
```

(Make it permanent by setting `issuer.environment: prod` in `helm/values-prod.yaml`. While you test with staging use `curl -k`, because browsers don't trust the staging CA.)

**5. What the chart does not own, and what that means**

- The `Certificate` is created by cert-manager and **owned by the Ingress**, not by the Helm release. `helm uninstall` deletes the Ingress, so the Certificate goes too. The **`crud-tls` Secret stays** (cert-manager does not delete it by default), and so does the Let's Encrypt **account key** Secret (`letsencrypt-<env>-account`). A reinstall with the same names reuses the still-valid certificate, so HTTPS comes back straight away. Delete them yourself (`kubectl -n crud delete secret crud-tls letsencrypt-staging-account letsencrypt-prod-account`) for a clean slate.
- `tls.secretName` must be unique per hostname in the namespace: two Ingresses naming the same Secret fight over it.
- If you rename `host`, cert-manager re-issues for the new name automatically (the Ingress's `tls.hosts` changed).
- **Using the ClusterIssuers you made by hand in §7.6 instead?** `--set issuer.create=false --set issuer.kind=ClusterIssuer --set tls.clusterIssuer=letsencrypt-prod`. The chart then only sets the annotation.

**6. Optional: let the chart own the `Certificate` explicitly.** Some teams prefer an explicit object (to set `duration`, `renewBefore`, several names, or a private key policy). Add a template like the one below, **and remove the issuer annotation line** from the `annotations:` block of `ingress.yaml`. Do not keep both: two Certificates writing the same Secret keep overwriting each other.

```yaml
# helm/crud-app/templates/certificate.yaml   (optional; not part of the chart above)
{{- if and (eq .Values.exposure.type "ingress") .Values.tls.enabled }}
apiVersion: cert-manager.io/v1
kind: Certificate
metadata:
  name: {{ .Values.tls.secretName }}
spec:
  secretName: {{ .Values.tls.secretName }}
  dnsNames: [{{ .Values.host | quote }}]
  issuerRef:
    kind: {{ .Values.issuer.kind }}
    name: {{ include "crud.issuerName" . }}
{{- end }}
```

With the Gateway (§10.8) the idea is identical, but the annotation sits on the **Gateway**: cert-manager creates one Certificate for each HTTPS listener (it needs `enableGatewayAPI`, §9.3), and the issuer's solver automatically becomes the `gatewayHTTPRoute` one.

### 10.8 Switch the release from Ingress to Gateway

Because the exposure method is a value, the migration of §9 becomes one `helm upgrade`:

1. Do the **prerequisites** of §9.2 and the cert-manager part of §9.3 (Gateway provider in Traefik, cert-manager with `enableGatewayAPI`; skip the `letsencrypt-gw-*` issuers, because the chart's issuer switches to a Gateway solver by itself) and make sure DNS is right.
2. Upgrade:

```bash
helm upgrade crud-app helm/crud-app -n crud -f helm/values-prod.yaml \
  --set exposure.type=gateway \
  --set tls.secretName=crud-gw-tls
kubectl -n crud get gateway,httproute,certificate -w
curl -I https://crud.YOUR_DOMAIN/actuator/health/readiness
```

3. Later, make it permanent by editing the two values (`exposure.type`, `tls.secretName`) in `helm/values-prod.yaml`. After the certificate is `READY`, add `--set gateway.redirectHttpToHttps=true` for the HTTP → HTTPS redirect.

Helm replaces the issuers' solver (Ingress → `HTTPRoute`), creates the Gateway and removes the Ingress in the **same** upgrade, so unlike §9 there is **no overlap**. A **new `tls.secretName`** is used on purpose, so the new certificate doesn't clash with the Ingress's `Certificate` object (the same name would be refused). Expect roughly a minute during which the site answers with Traefik's default certificate (a browser warning) until Let's Encrypt has issued the new one. If you can't accept that, use the staged migration in §9, or install a second release with a different `host` first.

### 10.9 Kompose and Helm

`kompose convert -c` writes a chart (`Chart.yaml` and `templates/*.yaml`), but **no `values.yaml`** and nothing templated: it is the same plain YAML as §6 inside a chart folder. To get a real chart, do what §10.3 does: replace the repeated parts with `{{ .Values.… }}`, add `if` blocks for the optional parts, and move the secrets out.

### 10.10 Common Helm problems

| Symptom | Likely cause / fix |
|---|---|
| `Error: execution error at (crud-app/templates/deployment.yaml…): existingSecret is required` | The `required` check: set `existingSecret` (the name of the Secret you made with `kubectl`). The same for `postgres.existingSecret` |
| Pods `CreateContainerConfigError` | That Secret doesn't exist in the release's namespace. Create it, then `kubectl -n crud rollout restart deployment/crud-app` |
| `rendered manifests contain a resource that already exists … cannot be imported into the current release` | Objects with the same names were created by plain `kubectl apply`. Delete them first (§10.5 note) |
| `cannot re-use a name that is still in use` | A release with that name exists: `helm list -A`; use `helm upgrade --install` or pick another name |
| `another operation (install/upgrade/rollback) is in progress` | A previous command was interrupted. `helm history crud-app -n crud`; roll back or `helm uninstall` and retry |
| `UPGRADE FAILED … field is immutable` | You changed something Kubernetes doesn't allow changing in place (a Deployment `selector`, a StatefulSet's `volumeClaimTemplates`). Uninstall and reinstall, or keep those fields stable |
| `--atomic` rolled back / `timed out waiting for the condition` | Look at why the pods weren't Ready: `kubectl -n crud describe pod …`, `kubectl -n crud logs …`. A slow JVM start on a small node is common: raise `--timeout` |
| The site isn't reachable although `helm status` says `deployed` | `deployed` only means Helm applied the YAML. Check the entrance as in §11: `describe ingress` / `describe gateway`, `get certificate` |
| Ingress is there but **no Certificate appears** | `tls.enabled` is false, or cert-manager isn't installed or can't see the Ingress (§10.7 prerequisites). With `issuer.create=false`, the name in `tls.clusterIssuer` doesn't exist |
| `no matches for kind "Issuer" in version "cert-manager.io/v1"` | cert-manager's CRDs aren't installed yet: install cert-manager first (§7.6 step 1) |
| `issuer.email is required when issuer.create=true` | Set `issuer.email` (or `issuer.create=false` to use an issuer you made yourself) |
| `ClusterIssuer "letsencrypt-staging" … already exists` | You use `issuer.kind=ClusterIssuer` and the §7.6 issuers (or another release) already have that name. Use the default `Issuer`, change `issuer.name`, or set `issuer.create=false` |
| `kubectl get issuer` shows `READY False` | Let's Encrypt registration failed: `kubectl -n crud describe issuer letsencrypt-staging` (bad email format, or no outbound internet from the cluster) |
| `helm template` works but `install` fails on Gateway/HTTPRoute | The Gateway API CRDs are missing in the cluster (§9.2 Step 1) |

---

## 11. kubectl essentials and debugging

Tip: `alias k=kubectl` and `kubectl config set-context --current --namespace=crud`.

### Inspect
```bash
kubectl cluster-info
kubectl get nodes -o wide
kubectl get pods -n crud -o wide          # -o wide shows node + IP
kubectl get all -n crud
kubectl get pods -A                       # all namespaces
kubectl get pod <pod> -o yaml
kubectl api-resources                     # list resource kinds
kubectl explain deployment.spec           # built-in docs
```

### Create / change / delete
```bash
kubectl apply -f file.yaml                # create or update (declarative)
kubectl delete -f file.yaml
kubectl delete pod <pod> -n crud          # RS/Deployment recreates it
kubectl edit deployment crud-app -n crud
kubectl create secret generic x --from-literal=K=V -n crud
```

### Debug (in rough order of use)
```bash
kubectl get pods -n crud                              # 1. status? Pending / CrashLoopBackOff / ImagePullBackOff?
kubectl describe pod <pod> -n crud                    # 2. Events at bottom explain most failures (OOMKilled, probe failures...)
kubectl logs <pod> -n crud                            # 3. app logs (Spring prints the stack trace and the "Caused by:" at the bottom)
kubectl logs <pod> -n crud --previous                 #    logs of the crashed prior container
kubectl logs -f -l app=crud-app -n crud               #    stream logs for all pods with label
kubectl exec -it <pod> -n crud -- sh                  # 4. shell inside the container
kubectl get events -n crud --sort-by=.lastTimestamp   # 5. cluster events
kubectl top nodes && kubectl top pods -n crud         # 6. CPU/mem (metrics-server): is the JVM near its 512Mi limit?
kubectl port-forward svc/crud-app 8080:80 -n crud     # 7. test a service from your laptop
kubectl get endpoints crud-app -n crud                #    empty = selector doesn't match pods / pods not ready
kubectl -n crud exec -it postgres-0 -- psql -U crud crudapp -c '\dt'   #    the database: do the tables users / items exist?
kubectl -n crud describe ingress crud-app             #    Ingress: rules, backends, events
kubectl -n crud describe gateway web                  #    Gateway: look for Accepted/Programmed = True, per-listener status
kubectl -n crud describe httproute crud-app           #    Route: Accepted + ResolvedRefs = True?
kubectl -n crud get certificate,certificaterequest,order,challenge   # HTTPS: where is the certificate stuck?
kubectl -n cert-manager logs deploy/cert-manager      #    cert-manager's own log
kubectl -n kube-system logs deploy/traefik            #    Traefik log (port mismatch errors show here)
kubectl run tmp --rm -it --image=busybox -n crud -- sh   # throwaway pod to test DNS/connectivity
# 8. still unexplained, or a node is NotReady? SSH into the node → §4.6 (crictl ps, journalctl -u k3s-agent, df -h)
```

### Common failures

| Symptom | Likely cause / fix |
|---|---|
| `ImagePullBackOff` | Wrong image name/tag, private repo without pull secret, or wrong CPU arch (built on an ARM Mac? use `--platform linux/amd64`). |
| `CrashLoopBackOff`, log says `Connection to postgres-0.postgres...:5432 refused` / `UnknownHostException` | Postgres isn't ready yet (the app restarts until it is) or the JDBC URL in `app-secret` is wrong. `kubectl -n crud get pods`, `get endpoints postgres` |
| `FATAL: password authentication failed for user "crud"` | The password in `app-secret` differs from the one Postgres stored on its first start (the Secret was changed later). Fix the Secret to match, or `ALTER USER` (§7.1), or delete the volume `data-postgres-0` to start over |
| `CrashLoopBackOff`, log says `Could not resolve placeholder 'JWT_SECRET'` or `JWT_SECRET must be at least 32 characters` | `app-secret` is missing that key, or it is too short. `describe secret app-secret` |
| `UnsupportedClassVersionError` | The jar was built with a newer Java than the runtime image. Keep both stages on Java 21 (§2) |
| Pod restarts and `describe pod` shows **`OOMKilled`** (exit 137) | The JVM exceeded the container's memory limit. Raise `limits.memory` (and check that the node has room), or lower `-XX:MaxRAMPercentage` |
| `Liveness probe failed` right after start, restart loop | The JVM needs longer than the `startupProbe` allows (36 x 5s). Raise `failureThreshold`, or give the pod more CPU |
| Pod `Running` but `0/1 READY` | The readiness probe fails: usually the database. `kubectl -n crud exec <pod> -- wget -qO- localhost:8080/actuator/health/readiness` (shows `DOWN`) and read the logs |
| `401 Unauthorized` on `/items` | No or an invalid token, or an expired one (60 min). Log in again. A token created before `JWT_SECRET` was rotated is invalid by design |
| `500` on register/login, log says `relation "users" does not exist` | `ddl-auto` is not `update`, or the app can't write to the DB. Check the first start's logs |
| `Pending` | No node has enough resources (two 512 Mi JVMs + Postgres need a 2 GB node or more), or PVC unbound → `describe pod`. |
| Service unreachable | `get endpoints` empty; label/selector mismatch; readiness probe failing. |
| Traefik answers **`404 page not found`** | No route matches: the `host:` differs from the name you typed, the `ingressClassName` is wrong, or the Service/port is wrong. `describe ingress`, `get endpoints crud-app` |
| Ingress exists but **no certificate / Secret appears** | The `cert-manager.io/cluster-issuer` annotation or the `tls:` block is missing, or the issuer name is misspelled. `describe ingress` and `kubectl -n crud get certificate` |
| Challenge `pending` (Ingress mode) | DNS doesn't point at the server or port 80 is closed. `kubectl -n crud describe challenge`; the issuer must have `ingress: ingressClassName: traefik` |
| Helm problems | See §10.10 |
| Gateway not `Programmed` / "port not matching entrypoint" in Traefik log | Listener `port` ≠ Traefik entrypoint port. Re-check §9.2 Step 3 (8000/8443). |
| `kubectl get gatewayclass` shows nothing or `ACCEPTED: Unknown` | The Gateway API provider isn't enabled (§9.2 Step 2) or the CRDs are missing (Step 1). Check `kubectl -n kube-system logs deploy/traefik`. |
| HTTPRoute `Accepted: False` | `parentRefs` name/sectionName wrong, or the route is in a different namespace than the Gateway (`from: Same`). |
| Certificate stays `READY: False` | `kubectl -n crud describe challenge`: DNS doesn't point at the server, **port 80 is closed** in the firewall, or the issuer's `parentRefs` doesn't match the Gateway. cert-manager never created anything? It was installed without `enableGatewayAPI=true` (§9.3). |
| Browser says "not secure" but the certificate is issued | It's the **staging** certificate. Switch to `letsencrypt-prod` (§7.6 Step 4). |
| Rate-limit error from Let's Encrypt | You retried too often against production. Wait, and test with `letsencrypt-staging` first. |
| `kubectl` timeout from laptop | Port 6443 blocked, or kubeconfig still points at `127.0.0.1`, or missing `--tls-san`. |
| HPA shows `<unknown>` | metrics-server not ready or pods lack `resources.requests`. |
| Node `NotReady` | SSH to it (§4.6): `systemctl status k3s-agent`, `journalctl -u k3s-agent -n 100`, then check the firewall (8472/udp, 10250/tcp) and disk (`df -h`). |
| Pod stuck `ContainerCreating` | `describe pod` Events first. Then on its node: `sudo k3s crictl images` (is the image pulled?), `journalctl -u k3s-agent`, `df -h`. |
| Secret missing / `CreateContainerConfigError` | The Secrets weren't created before the app. Run the `kubectl create secret` commands from §7.1, then `kubectl -n crud rollout restart deployment/crud-app`. |

### Cheat-sheet: cleanup
```bash
helm -n crud uninstall crud-app          # if you used the chart (§10); keeps the Postgres volume, your Secrets and the TLS Secret
kubectl delete namespace crud            # removes everything in it (PVCs too, and the TLS Secret)
helm -n cert-manager uninstall cert-manager   # if you installed cert-manager
# uninstall k3s:  /usr/local/bin/k3s-uninstall.sh (master)  /usr/local/bin/k3s-agent-uninstall.sh (worker)
```

---

## 12. Next steps

- **Schema migrations:** replace `ddl-auto: update` with **Flyway** (Boot 4 starter: `spring-boot-starter-flyway`) and set `ddl-auto: validate`. It also removes the first-start race between replicas (§7.3).
- **Database:** one Postgres pod on local-path storage is for learning. For real data use a managed database (DigitalOcean Managed PostgreSQL, Neon…: `--set postgres.enabled=false` and put its JDBC URL in `app-secret`) or a Postgres operator such as CloudNativePG, and take backups (`pg_dump` to object storage).
- **Auth:** add refresh tokens, roles/authorities in the JWT, and rate-limit `/auth/login`. If a React front end on another domain calls the API, add a CORS configuration to `SecurityConfig`.
- **Observability:** add `micrometer-registry-prometheus`, expose `/actuator/prometheus` only inside the cluster, and scrape it with Prometheus.
- **Image size and start-up:** layered jars (`spring-boot:build-image`, or `java -Djarmode=tools extract`) make rebuilds faster; CDS/AOT or GraalVM native images cut start-up and memory a lot, at the cost of a harder build.
- **Gateway features you now get for free:** weighted canaries, redirects, header rules and multiple apps behind one Gateway (§8.1). Add more `HTTPRoute`s on the same Gateway; use a `ReferenceGrant` to route to Services in other namespaces.
- **Wildcard / DNS-01 certificates:** HTTP-01 can't issue `*.example.com`; use a DNS-01 solver with your DNS provider's API.
- **Publish the chart:** `helm package helm/crud-app` and push it to an OCI registry (`helm push`), then `helm install` it from anywhere, or let **Argo CD / Flux** install it from Git (GitOps).
- **Config hygiene:** move non-secret config to a `ConfigMap` (or chart values); never commit real secrets. Create them with `kubectl create secret` (§7.1) or encrypt them with sealed-secrets/SOPS.
- **CI/CD:** GitHub Actions → `mvn package`, build & push image → `helm upgrade --install --atomic --set image.tag=$GITHUB_SHA`.
- **Load balancer:** not needed on k3s. A DigitalOcean Load Balancer only adds a single stable IP and failover across nodes.
- **Costs:** destroy droplets when finished. DigitalOcean bills while they exist.

---

## 13. What was tested while writing this guide

| Item | Status |
|---|---|
| Every plain Kubernetes / cert-manager / Gateway API / HelmChartConfig YAML file and `application.yml` parse as valid YAML (17 blocks); `pom.xml` is well-formed XML | ✅ ran (syntax only: not validated against Kubernetes schemas, because `kubeconform` was not available) |
| The 11 Java files of §1 pass the Java 21 **parser** (`javac`): no syntax errors | ✅ ran (syntax only) |
| The Java code **compiles and runs** against Spring Boot 4.1 (JWT sign/verify, `/auth`, `/items`, JPA against a real PostgreSQL) | ⚠️ **not run.** The sandbox had no network access, so Maven could not download Spring Boot. The code uses the documented Spring Security resource-server APIs (`NimbusJwtEncoder`/`NimbusJwtDecoder` with an HMAC key) and the Boot 4 starter names, but run `mvn package` and the `curl` tests in §1 first |
| Helm chart templates: every `{{ if / range / define }}` has a matching `{{ end }}` | ✅ ran (a structural check only) |
| `helm lint`, `helm template` for `ingress`, `gateway`, TLS off, autoscaling off, Postgres off | ⚠️ **not run**: Helm is not installed in the environment I wrote this in. The chart is the Node.js chart you attached (whose lint and render checks were run) with the app, probes, ports and database objects changed. Run `helm lint helm/crud-app --strict --set host=crud.example.com` and `helm template` (§10.4) before installing |
| The chart's `issuer.yaml`, the `crud.issuerName` / `crud.issuerAnnotation` helpers, and the Ingress/Gateway annotations that use them | ⚠️ **not rendered**: only checked for balanced `{{ if/range/end }}` and by reading. `dict` + `range` over the two environments, and the `Issuer` vs `ClusterIssuer` annotation key, are the parts to look at in `helm template` output (§10.7 has the command) |
| **Kompose**: the table in §6.3 and the checks in §6.4 | ⚠️ **not run**, they describe Kompose's documented behaviour. Run `kompose convert -o out` and compare |
| The certificate flow of §10.7 (cert-manager creating the `Certificate` from the Ingress annotation, HTTP-01 through the Traefik solver, the Secret surviving `helm uninstall`) | ⚠️ **not run on a cluster.** It follows cert-manager's documented Ingress behaviour and is the same mechanism your Node.js guide uses in §7.6 (there the issuers are plain YAML; here the chart creates them); the `kubectl get certificate,order,challenge` commands in §10.7 let you watch each step |
| **A real k3s cluster:** Traefik's Ingress and Gateway providers side by side, the 8000/8443 ports, issuance through both solvers, the §9 cut-over, `helm install/upgrade/rollback/test`, moving Postgres from plain YAML to Helm, JVM memory sizing on a 2 GB droplet | ⚠️ **not run.** Steps follow the k3s, Traefik, cert-manager, Gateway API and Helm documentation. The Gateway API (v1.4.0), cert-manager (v1.21.3) and Kompose (v1.37.0) versions are carried over from your Node.js guide; check for newer ones |
| Spring Boot version and Boot 4 starter names (`spring-boot-starter-webmvc`, `-<x>-test`, `-flyway`) | ✅ checked against spring.io (4.1.1 released 20 Aug 2026; the "Modularizing Spring Boot" article for the starters). I could not open the Boot 4.0 migration guide, so the artifact name `spring-boot-starter-security-oauth2-resource-server` comes from a pom that VS Code's Initializr generated for you (Boot 4.2.0), not from the docs. The first draft of this guide used `spring-boot-starter-oauth2-resource-server`, which was wrong. `-validation` and `-actuator` follow the `spring-boot-starter-<technology>` pattern but were not confirmed: add them through the Initializr picker if Maven can't resolve them |
| `docker build`, Docker Hub, DigitalOcean, Let's Encrypt | ⚠️ **not run** |