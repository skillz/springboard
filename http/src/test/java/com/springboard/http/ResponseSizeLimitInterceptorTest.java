package com.springboard.http;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.client.MockClientHttpResponse;

import io.netty.handler.timeout.ReadTimeoutException;
import reactor.core.Exceptions;

class ResponseSizeLimitInterceptorTest {

	private InputStream bounded(int bodyBytes, long maxBytes) {
		return new ResponseSizeLimitInterceptor.BoundedInputStream(new ByteArrayInputStream(new byte[bodyBytes]), maxBytes);
	}

	@Test
	void bodyAtTheCap_isReadWhole() throws IOException {
		assertThat(bounded(100, 100).readAllBytes()).hasSize(100);
	}

	@Test
	void bodyOneByteOverTheCap_fails() {
		assertThatThrownBy(() -> bounded(101, 100).readAllBytes())
				.isInstanceOf(ResponseTooLargeException.class)
				.hasMessage("response body exceeds 100 bytes");
	}

	@Test
	void singleByteReads_countToo() throws IOException {
		InputStream in = bounded(3, 2);

		assertThat(in.read()).isZero();
		assertThat(in.read()).isZero();
		assertThatThrownBy(in::read).isInstanceOf(ResponseTooLargeException.class);
	}

	@Test
	void endOfStream_isNotCounted() throws IOException {
		InputStream in = bounded(1, 1);

		assertThat(in.read()).isZero();
		assertThat(in.read()).isEqualTo(-1);
		assertThat(in.read(new byte[4], 0, 4)).isEqualTo(-1);
	}

	@Test
	void uncheckedFailureFromTheUnderlyingStream_becomesAnIoException() {
		InputStream failing = new InputStream() {
			@Override
			public int read() {
				throw Exceptions.propagate(ReadTimeoutException.INSTANCE);
			}

			@Override
			public int read(byte[] b, int off, int len) {
				throw Exceptions.propagate(new IOException("connection reset"));
			}
		};
		InputStream in = new ResponseSizeLimitInterceptor.BoundedInputStream(failing, 100);

		assertThatThrownBy(in::read).isInstanceOf(IOException.class).hasCause(ReadTimeoutException.INSTANCE);
		assertThatThrownBy(() -> in.read(new byte[4], 0, 4)).isExactlyInstanceOf(IOException.class)
				.hasMessage("connection reset");
	}

	/** Tells whether the body stream was closed early, which discards the connection. */
	static final class TrackedBody extends FilterInputStream {

		boolean closed;

		TrackedBody(int bytes) {
			super(new ByteArrayInputStream(new byte[bytes]));
		}

		@Override
		public void close() throws IOException {
			closed = true;
			super.close();
		}
	}

	private ResponseSizeLimitInterceptor.BoundedResponse response(TrackedBody body) {
		return new ResponseSizeLimitInterceptor.BoundedResponse(new MockClientHttpResponse(body, HttpStatus.OK), 1_000_000);
	}

	@Test
	void close_readsOutASmallRemainder_soTheConnectionCanBeReused() throws IOException {
		TrackedBody body = new TrackedBody(ResponseSizeLimitInterceptor.BoundedResponse.DRAIN_LIMIT);

		response(body).close();

		assertThat(body.available()).isZero();
	}

	@Test
	void close_cutsALargerRemainder_insteadOfDownloadingIt() throws IOException {
		TrackedBody body = new TrackedBody(1_000_000);

		response(body).close();

		assertThat(body.closed).isTrue();
		assertThat(body.available()).isGreaterThan(1_000_000 - 2 * ResponseSizeLimitInterceptor.BoundedResponse.DRAIN_LIMIT);
	}

	@Test
	void abort_readsNothing() throws IOException {
		TrackedBody body = new TrackedBody(10);

		response(body).abort();

		assertThat(body.closed).isTrue();
		assertThat(body.available()).isEqualTo(10);
	}
}
