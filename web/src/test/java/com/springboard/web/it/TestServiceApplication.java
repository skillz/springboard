package com.springboard.web.it;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import com.springboard.data.BaseRequest;
import com.springboard.data.Response;
import com.springboard.data.ResponseStatus;
import com.springboard.domain.BaseDto;
import com.springboard.exception.ErrorCode;
import com.springboard.exception.NotFoundException;
import com.springboard.exception.SpringboardException;
import com.springboard.web.context.RequestContext;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.experimental.SuperBuilder;

/** A minimal service built the way a real service would be, with springboard-web on the classpath. */
@SpringBootApplication
public class TestServiceApplication {

	enum TestErrorCode implements ErrorCode {
		ITEM_NOT_FOUND, ITEM_CONFLICT;

		@Override
		public String format(Object... args) {
			return name() + " " + List.of(args);
		}

		@Override
		public String userMessage() {
			return this == ITEM_NOT_FOUND ? "We couldn't find that item." : "That item changed meanwhile.";
		}
	}

	static class ConflictException extends SpringboardException {
		ConflictException() {
			super(409, TestErrorCode.ITEM_CONFLICT);
		}
	}

	@Data
	@SuperBuilder
	@NoArgsConstructor
	@EqualsAndHashCode(callSuper = true)
	public static class ItemDto extends BaseDto<Long> {
		@NotBlank
		private String name;
		private String colour;
	}

	public static class ItemRequest extends BaseRequest<Void, ItemDto> {
	}

	@RestController
	@RequiredArgsConstructor
	static class TestController {

		private final RequestContext requestContext;

		@GetMapping("/test/context")
		Map<String, Object> context() {
			return Map.of(
					"requestId", requestContext.getRequestId(),
					"userId", String.valueOf(requestContext.getUserId()),
					"tenantId", String.valueOf(requestContext.getTenantId()),
					"platform", String.valueOf(requestContext.getPlatform()));
		}

		@GetMapping("/test/me")
		Response<Long> me() {
			return Response.<Long>builder().status(ResponseStatus.SUCCESS).data(requestContext.requireUserId()).build();
		}

		@GetMapping("/test/missing")
		Response<Void> missing() {
			throw new NotFoundException(TestErrorCode.ITEM_NOT_FOUND, 7);
		}

		@GetMapping("/test/conflict")
		Response<Void> conflict() {
			throw new ConflictException();
		}

		@GetMapping("/test/boom")
		Response<Void> boom() {
			throw new IllegalStateException("database password is hunter2");
		}

		@GetMapping("/test/async-boom")
		CompletableFuture<Response<Void>> asyncBoom() {
			return CompletableFuture.failedFuture(new IllegalStateException("async failure"));
		}

		@GetMapping("/test/unavailable")
		Response<Void> unavailable() {
			throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "maintenance");
		}

		@PostMapping("/test/items")
		Response<ItemDto> create(@Valid @RequestBody ItemRequest request) {
			ItemDto item = request.getBody();
			item.setId(1L);
			return Response.<ItemDto>builder().status(ResponseStatus.SUCCESS).data(item).build();
		}
	}
}
