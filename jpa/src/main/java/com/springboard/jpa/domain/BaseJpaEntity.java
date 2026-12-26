package com.springboard.jpa.domain;

import java.io.Serializable;
import java.time.Instant;

import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import jakarta.persistence.Column;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.MappedSuperclass;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

/**
 * Base for every JPA entity: id, creation and update timestamps, and an optimistic-lock version.
 * The fields match {@code BaseDto} one to one, so a {@code BaseMapper} maps them without config.
 *
 * <p>{@code @MappedSuperclass}: the columns live on each entity's own table. The id is assigned
 * by Postgres ({@code BIGINT GENERATED ALWAYS AS IDENTITY}, or {@code INTEGER} for
 * {@code BaseJpaEntity<Integer>}). Hibernate can't batch inserts with identity ids; bulk inserts
 * go through {@code JdbcClient} instead (see artifacts/jpa.md).
 *
 * <p>No {@code equals}/{@code hashCode}: identity-based equality is the safe default for
 * entities whose id is null until they are persisted.
 */
@MappedSuperclass
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
@AllArgsConstructor
public abstract class BaseJpaEntity<ID extends Serializable> {

	@Id
	@GeneratedValue(strategy = GenerationType.IDENTITY)
	protected ID id;

	@CreationTimestamp
	@Column(name = "created_at", nullable = false, updatable = false)
	protected Instant createdAt;

	@UpdateTimestamp
	@Column(name = "updated_at", nullable = false)
	protected Instant updatedAt;

	@Version
	@Column(name = "version", nullable = false)
	protected Integer version;
}
