package com.springboard.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.mapstruct.Mapper;
import org.mapstruct.factory.Mappers;

import com.springboard.utils.DefaultObjectMapper;

import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/** Exercises BaseMapper through a MapStruct-generated implementation, as services use it. */
class BaseMapperTest {

	@Data
	@SuperBuilder
	@NoArgsConstructor
	@EqualsAndHashCode(callSuper = true)
	static class WalletDto extends BaseDto<Long> {
		private String currency;
		private Long balance;
	}

	@Data
	@NoArgsConstructor
	static class WalletRow {
		private Long id;
		private Instant createdAt;
		private Instant updatedAt;
		private Integer version;
		private String currency;
		private Long balance;
	}

	@Mapper
	interface WalletMapper extends BaseMapper<WalletDto, WalletRow> {
	}

	private final WalletMapper mapper = Mappers.getMapper(WalletMapper.class);

	@Test
	void patch_copiesNonNullFields_andKeepsTheRest() {
		WalletDto target = WalletDto.builder().id(1L).version(3).currency("USD").balance(100L).build();
		WalletDto patch = WalletDto.builder().balance(250L).build();

		mapper.patch(patch, target);

		assertThat(target.getBalance()).isEqualTo(250L);
		assertThat(target.getCurrency()).isEqualTo("USD");
		assertThat(target.getId()).isEqualTo(1L);
		assertThat(target.getVersion()).isEqualTo(3);
	}

	@Test
	void patch_neverCopiesTheBaseFields_soAClientCannotRetargetTheRow() {
		Instant created = Instant.parse("2026-01-01T00:00:00Z");
		Instant updated = Instant.parse("2026-02-01T00:00:00Z");
		WalletDto target = WalletDto.builder().id(1L).version(3).createdAt(created).updatedAt(updated)
				.currency("USD").balance(100L).build();
		WalletDto patch = WalletDto.builder().id(999L).version(0).createdAt(Instant.EPOCH).updatedAt(Instant.EPOCH)
				.balance(250L).build();

		mapper.patch(patch, target);

		assertThat(target.getId()).isEqualTo(1L);
		assertThat(target.getVersion()).isEqualTo(3);
		assertThat(target.getCreatedAt()).isEqualTo(created);
		assertThat(target.getUpdatedAt()).isEqualTo(updated);
		assertThat(target.getBalance()).isEqualTo(250L);
	}

	@Test
	void entityAndDto_mapBothWays_includingBaseFields() {
		WalletDto dto = WalletDto.builder()
				.id(7L).version(2).createdAt(Instant.EPOCH).currency("INR").balance(5L).build();

		WalletDto back = mapper.fromEntity(mapper.toEntity(dto));

		assertThat(back).isEqualTo(dto);
	}

	@Test
	void dto_serializesBaseFieldsWithShortKeys() {
		WalletDto dto = WalletDto.builder().id(7L).createdAt(Instant.EPOCH).version(1).build();

		assertThat(DefaultObjectMapper.getInstance().readTree(DefaultObjectMapper.convertObjectToJsonString(dto)))
				.isEqualTo(DefaultObjectMapper.getInstance().readTree("{\"id\":7,\"crat\":\"1970-01-01T00:00:00Z\",\"v\":1}"));
	}
}
