package com.aerotrace.identity.model.entity;

import com.aerotrace.audit.AuditableEntity;
import com.aerotrace.common.security.Role;
import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.springframework.data.domain.Persistable;

/**
 * An application user. The id is assigned by the application (a random UUID), so the entity says it
 * is new until it has been stored, which lets Spring Data insert it without a lookup first.
 *
 * <p>The password is only ever a salted hash. The passenger reference is a pseudonym ("P-" plus 20
 * digits), never an email address or name.
 */
@Entity
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "app_user", schema = "identity")
public class AppUserEntity extends AuditableEntity implements Persistable<UUID> {

  @Id private UUID id;

  @Column(nullable = false, unique = true, length = 64)
  private String username;

  @Column(unique = true, length = 150)
  private String email;

  @Column(name = "full_name", length = 150)
  private String fullName;

  @Column(name = "password_hash", nullable = false, length = 100)
  private String passwordHash;

  @Column(name = "passenger_ref", unique = true, length = 22)
  private String passengerRef;

  @Column(nullable = false)
  private boolean enabled = true;

  /** False for a self-registered passenger until the address is proven (ADR 0006). */
  @Column(name = "email_verified", nullable = false)
  private boolean emailVerified = true;

  @ElementCollection(fetch = FetchType.EAGER)
  @CollectionTable(
      name = "user_role",
      schema = "identity",
      joinColumns = @JoinColumn(name = "user_id"))
  @Column(name = "role", nullable = false, length = 20)
  @Enumerated(EnumType.STRING)
  private Set<Role> roles = new HashSet<>();

  @Getter(AccessLevel.NONE)
  @Transient
  private boolean isNew = true;

  public AppUserEntity(
      UUID id,
      String username,
      String email,
      String fullName,
      String passwordHash,
      String passengerRef,
      Set<Role> roles) {
    this(id, username, email, fullName, passwordHash, passengerRef, roles, true);
  }

  public AppUserEntity(
      UUID id,
      String username,
      String email,
      String fullName,
      String passwordHash,
      String passengerRef,
      Set<Role> roles,
      boolean emailVerified) {
    this.emailVerified = emailVerified;
    this.id = id;
    this.username = username;
    this.email = email;
    this.fullName = fullName;
    this.passwordHash = passwordHash;
    this.passengerRef = passengerRef;
    this.roles = new HashSet<>(roles);
  }

  /** The address was proven. */
  public void verifyEmail() {
    this.emailVerified = true;
  }

  /** Replaces the password with the hash of a new one. */
  public void changePassword(String newPasswordHash) {
    this.passwordHash = newPasswordHash;
  }

  @PostLoad
  @PostPersist
  void markStored() {
    isNew = false;
  }

  @Override
  public boolean isNew() {
    return isNew;
  }
}
