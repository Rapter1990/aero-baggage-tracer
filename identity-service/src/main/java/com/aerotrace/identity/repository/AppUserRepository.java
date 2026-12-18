package com.aerotrace.identity.repository;

import com.aerotrace.identity.model.entity.AppUserEntity;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** Access to users. Lookups are by the lower-cased username or email. */
public interface AppUserRepository extends JpaRepository<AppUserEntity, UUID> {

  /** The user with its roles, in one query. */
  @Query("select u from AppUserEntity u left join fetch u.roles where u.username = :username")
  Optional<AppUserEntity> findByUsername(@Param("username") String username);

  /**
   * Locks the user row until the end of the transaction, so that two sign-ins of one user make room
   * for their sessions one after the other. Needs a running transaction.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select u.id from AppUserEntity u where u.id = :id")
  List<UUID> lockById(@Param("id") UUID id);

  /**
   * Deletes the accounts that never proved their address and were created before the cutoff, which
   * frees their username and email; their tokens and roles go with them. Returns how many.
   */
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query("delete from AppUserEntity u where u.emailVerified = false and u.createdAt < :cutoff")
  int deleteUnverifiedCreatedBefore(@Param("cutoff") Instant cutoff);

  @Query("select u from AppUserEntity u left join fetch u.roles where u.email = :email")
  Optional<AppUserEntity> findByEmail(@Param("email") String email);
}
