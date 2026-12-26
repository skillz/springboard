package com.springboard.jpa.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.mapstruct.Mapper;
import org.mapstruct.factory.Mappers;

import com.springboard.domain.BaseDto;
import com.springboard.domain.BaseMapper;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;

/**
 * BaseJpaEntity's fields line up with BaseDto's by Java name, so a plain {@code BaseMapper} maps
 * them with no {@code @Mapping}; MapStruct goes through both @SuperBuilders.
 */
class BaseJpaEntityMappingTest {

	@Getter
	@Setter
	@SuperBuilder
	@NoArgsConstructor
	static class WalletEntity extends BaseJpaEntity<Long> {
		private Long userId;
		private Long balance;
	}

	@Data
	@SuperBuilder
	@NoArgsConstructor
	@EqualsAndHashCode(callSuper = true)
	static class WalletDto extends BaseDto<Long> {
		private Long userId;
		private Long balance;
	}

	@Mapper
	interface WalletMapper extends BaseMapper<WalletDto, WalletEntity> {
	}

	private static final Instant CREATED = Instant.parse("2026-12-26T10:15:30.123456Z");
	private static final Instant UPDATED = Instant.parse("2026-12-26T11:00:00Z");

	private final WalletMapper mapper = Mappers.getMapper(WalletMapper.class);

	@Test
	void fromEntity_mapsBaseAndOwnFields() {
		WalletEntity entity = WalletEntity.builder()
				.id(7L).createdAt(CREATED).updatedAt(UPDATED).version(2).userId(1L).balance(500L).build();

		WalletDto dto = mapper.fromEntity(entity);

		assertThat(dto.getId()).isEqualTo(7L);
		assertThat(dto.getCreatedAt()).isEqualTo(CREATED);
		assertThat(dto.getUpdatedAt()).isEqualTo(UPDATED);
		assertThat(dto.getVersion()).isEqualTo(2);
		assertThat(dto.getUserId()).isEqualTo(1L);
		assertThat(dto.getBalance()).isEqualTo(500L);
	}

	@Test
	void toEntity_mapsBaseAndOwnFields() {
		WalletDto dto = WalletDto.builder()
				.id(7L).createdAt(CREATED).updatedAt(UPDATED).version(2).userId(1L).balance(500L).build();

		WalletEntity entity = mapper.toEntity(dto);

		assertThat(entity.getId()).isEqualTo(7L);
		assertThat(entity.getCreatedAt()).isEqualTo(CREATED);
		assertThat(entity.getUpdatedAt()).isEqualTo(UPDATED);
		assertThat(entity.getVersion()).isEqualTo(2);
		assertThat(entity.getUserId()).isEqualTo(1L);
		assertThat(entity.getBalance()).isEqualTo(500L);
	}

	@Test
	void newDto_mapsToTransientEntity_withNullIdAndVersion() {
		WalletEntity entity = mapper.toEntity(WalletDto.builder().userId(1L).balance(10L).build());

		assertThat(entity.getId()).isNull();
		assertThat(entity.getVersion()).isNull();
		assertThat(entity.getCreatedAt()).isNull();
	}

	@Test
	void nullMapsToNull() {
		assertThat(mapper.fromEntity(null)).isNull();
		assertThat(mapper.toEntity(null)).isNull();
	}
}
