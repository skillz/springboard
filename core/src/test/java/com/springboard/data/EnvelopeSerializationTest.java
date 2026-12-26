package com.springboard.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.springboard.utils.DefaultObjectMapper;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;
import tools.jackson.core.type.TypeReference;

/** Wire-format round trips: the short keys are the public contract. */
class EnvelopeSerializationTest {

	@Data
	@NoArgsConstructor
	@AllArgsConstructor
	static class Item {
		private String name;
	}

	static class ItemRequest extends BaseRequest<ItemRequest.Filters, Item> {
		@Data
		static class Filters {
			private String status;
		}
	}

	@Test
	void response_usesShortKeys_andOmitsNulls() {
		Response<Item> response = Response.<Item>builder()
				.status(ResponseStatus.SUCCESS)
				.data(new Item("a"))
				.pagination(Pagination.builder().total(10).offset(0).limit(5).build())
				.build();

		String json = DefaultObjectMapper.convertObjectToJsonString(response);

		assertThat(DefaultObjectMapper.getInstance().readTree(json)).isEqualTo(DefaultObjectMapper.getInstance()
				.readTree("{\"s\":1,\"d\":{\"name\":\"a\"},\"p\":{\"t\":10,\"o\":0,\"l\":5}}"));
	}

	@Test
	void response_roundTripsWithGenericPayload() {
		String json = "{\"s\":0,\"m\":\"nope\",\"d\":[{\"name\":\"a\"}]}";

		Response<List<Item>> response = DefaultObjectMapper.convertJsonStringToObject(
				json, new TypeReference<Response<List<Item>>>() { });

		assertThat(response.getStatus()).isEqualTo(ResponseStatus.FAILED);
		assertThat(response.getMessage()).isEqualTo("nope");
		assertThat(response.getData()).containsExactly(new Item("a"));
	}

	@Test
	void request_bindsShortKeys() {
		String json = "{\"f\":{\"status\":\"open\"},\"b\":{\"name\":\"a\"},\"p\":[\"id\"],\"o\":20,\"l\":10,\"x\":1}";

		ItemRequest request = DefaultObjectMapper.convertJsonStringToObject(json, ItemRequest.class);

		assertThat(request.getFilters().getStatus()).isEqualTo("open");
		assertThat(request.getBody()).isEqualTo(new Item("a"));
		assertThat(request.getProjections()).containsExactly("id");
		assertThat(request.getOffset()).isEqualTo(20);
		assertThat(request.getLimit()).isEqualTo(10);
	}

	@Test
	void responseStatus_unknownCode_isRejected() {
		assertThatThrownBy(() -> ResponseStatus.fromValue(7)).isInstanceOf(IllegalArgumentException.class);
	}
}
