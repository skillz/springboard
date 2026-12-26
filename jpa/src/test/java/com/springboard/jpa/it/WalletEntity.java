package com.springboard.jpa.it;

import com.springboard.jpa.domain.BaseJpaEntity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

@Entity
@Table(name = "wallet")
@Getter
@Setter
@SuperBuilder
@NoArgsConstructor
public class WalletEntity extends BaseJpaEntity<Long> {

	@Column(name = "user_id", nullable = false)
	private Long userId;

	@Column(nullable = false)
	private Long balance;
}
