package com.springboard.http;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import lombok.RequiredArgsConstructor;
import reactor.core.Exceptions;

/**
 * Fails a response whose body is larger than {@code maxBytes}, so one upstream can't fill the heap.
 * A success declaring a {@code Content-Length} over the cap fails before reading; any other body fails
 * once the cap is passed. RestClient has no limit of its own.
 */
@RequiredArgsConstructor
class ResponseSizeLimitInterceptor implements ClientHttpRequestInterceptor {

	private final long maxBytes;

	@Override
	public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
			throws IOException {
		BoundedResponse response = new BoundedResponse(execution.execute(request, body), maxBytes);
		if (declaresTooLargeABody(request, response)) {
			response.abort();
			throw new ResponseTooLargeException(maxBytes);
		}
		return response;
	}

	/**
	 * Only a success is failed on its declared length: a HEAD response has no body whatever it declares,
	 * and an error keeps its status, its body read only up to the error-body limit.
	 */
	private boolean declaresTooLargeABody(HttpRequest request, ClientHttpResponse response) throws IOException {
		return request.getMethod() != HttpMethod.HEAD && response.getStatusCode().is2xxSuccessful()
				&& response.getHeaders().getContentLength() > maxBytes;
	}

	@RequiredArgsConstructor
	static final class BoundedResponse implements ClientHttpResponse {

		static final int DRAIN_LIMIT = 8 * 1024;

		private final ClientHttpResponse delegate;
		private final long maxBytes;
		private InputStream body;

		@Override
		public HttpStatusCode getStatusCode() throws IOException {
			return delegate.getStatusCode();
		}

		@Override
		public String getStatusText() throws IOException {
			return delegate.getStatusText();
		}

		@Override
		public HttpHeaders getHeaders() {
			return delegate.getHeaders();
		}

		@Override
		public InputStream getBody() throws IOException {
			if (body == null) {
				body = new BoundedInputStream(delegate.getBody(), maxBytes);
			}
			return body;
		}

		/**
		 * Spring's close reads the rest of the body to the end, however large, slow or endless it is. Here
		 * a body that ends within {@link #DRAIN_LIMIT} more bytes is read out, so the connection goes back to
		 * the pool; anything longer is cut, which discards the connection.
		 */
		@Override
		public void close() {
			try {
				InputStream raw = delegate.getBody();
				if (!endsWithin(raw, DRAIN_LIMIT)) {
					raw.close();
				}
			} catch (IOException | RuntimeException failed) {
				cut();
			}
			closeDelegate();
		}

		/** Closes without reading any of the body: the connection is discarded. */
		void abort() {
			cut();
			closeDelegate();
		}

		private boolean endsWithin(InputStream raw, int limit) throws IOException {
			if (raw.read() < 0) {
				return true;
			}
			byte[] scratch = new byte[1024];
			for (int left = limit - 1; left > 0; ) {
				int n = raw.read(scratch, 0, Math.min(scratch.length, left));
				if (n < 0) {
					return true;
				}
				left -= n;
			}
			return false;
		}

		private void cut() {
			try {
				delegate.getBody().close();
			} catch (IOException | RuntimeException alreadyGone) {
				// the connection is closed either way
			}
		}

		private void closeDelegate() {
			try {
				delegate.close();
			} catch (RuntimeException alreadyFailed) {
				// the stream already failed; the connection is discarded
			}
		}
	}

	static final class BoundedInputStream extends FilterInputStream {

		private final long maxBytes;
		private long read;

		BoundedInputStream(InputStream in, long maxBytes) {
			super(in);
			this.maxBytes = maxBytes;
		}

		@Override
		public int read() throws IOException {
			int b;
			try {
				b = super.read();
			} catch (RuntimeException e) {
				throw readFailure(e);
			}
			if (b >= 0) {
				count(1);
			}
			return b;
		}

		@Override
		public int read(byte[] buffer, int offset, int length) throws IOException {
			int n;
			try {
				n = super.read(buffer, offset, length);
			} catch (RuntimeException e) {
				throw readFailure(e);
			}
			if (n > 0) {
				count(n);
			}
			return n;
		}

		/**
		 * Spring's Reactor Netty stream throws a timeout or a dropped connection mid-body unchecked. As an
		 * IOException it takes the same path as any other I/O failure, to a 504 or a 502.
		 */
		private IOException readFailure(RuntimeException e) {
			Throwable cause = Exceptions.unwrap(e);
			return cause instanceof IOException io ? io : new IOException(cause);
		}

		private void count(int n) throws ResponseTooLargeException {
			read += n;
			if (read > maxBytes) {
				throw new ResponseTooLargeException(maxBytes);
			}
		}
	}
}
