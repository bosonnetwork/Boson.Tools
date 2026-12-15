/*
 * Copyright (c) 2026 -      bosonnetwork.io
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package io.bosonnetwork.cli.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.Test;

import io.vertx.core.Vertx;

import io.bosonnetwork.Id;
import io.bosonnetwork.crypto.CryptoIdentity;
import io.bosonnetwork.datachannel.ChannelException;
import io.bosonnetwork.datachannel.DataChannelManager;
import io.bosonnetwork.datachannel.SignalMessage;
import io.bosonnetwork.datachannel.SignalingChannel;
import io.bosonnetwork.datachannel.tunnel.Tunnel;
import io.bosonnetwork.datachannel.tunnel.TunnelEndpoint;

class TunnelApprovalTests {
	@Test
	void decliningAnOfferKeepsIceIdleAndTheNextOfferCanBeApproved() throws Exception {
		try (Fixture fixture = new Fixture()) {
			CompletableFuture<Tunnel> declined = fixture.offer();
			fixture.awaitPrompt();
			assertFalse(declined.isDone());
			assertEquals(0, fixture.iceRequests.get());
			fixture.answers.add("no");
			ExecutionException failure = assertThrows(ExecutionException.class, () -> declined.get(5, TimeUnit.SECONDS));
			assertEquals(ChannelException.ErrorCode.REJECTED,
					assertInstanceOf(ChannelException.class, failure.getCause()).getCode());
			assertEquals(0, fixture.iceRequests.get());

			CompletableFuture<Tunnel> approved = fixture.offer();
			fixture.awaitPrompt();
			assertEquals(0, fixture.iceRequests.get());
			fixture.answers.add("yes");
			assertNotNull(approved.get(8, TimeUnit.SECONDS));
			assertNotNull(fixture.accepted.get(5, TimeUnit.SECONDS));
			assertEquals(1, fixture.iceRequests.get());
		}
	}

	@Test
	void aReplyToACancelledPromptCannotStartIce() throws Exception {
		try (Fixture fixture = new Fixture()) {
			CompletableFuture<Tunnel> opening = fixture.offer();
			fixture.awaitPrompt();
			assertTrue(opening.cancel(false));
			String warning = fixture.warnings.poll(5, TimeUnit.SECONDS);
			assertNotNull(warning);
			assertTrue(warning.contains("cancelled"), warning);
			fixture.answers.add("yes");
			fixture.sender.closeAll().get(5, TimeUnit.SECONDS);
			assertFalse(fixture.accepted.isDone());
			assertEquals(0, fixture.iceRequests.get());
		}
	}

	private static final class Fixture implements AutoCloseable {
		final BlockingQueue<String> prompts = new LinkedBlockingQueue<>();
		final BlockingQueue<String> answers = new LinkedBlockingQueue<>();
		final BlockingQueue<String> warnings = new LinkedBlockingQueue<>();
		final CompletableFuture<Tunnel> accepted = new CompletableFuture<>();
		final AtomicInteger iceRequests = new AtomicInteger();
		final Vertx vertx = Vertx.vertx();
		final CryptoIdentity alice = new CryptoIdentity();
		final CryptoIdentity bob = new CryptoIdentity();
		final DataChannelManager sender;
		final DataChannelManager receiver;
		final TunnelCommand.InteractiveApproval approval;

		Fixture() throws Exception {
			Map<Id, BiConsumer<Id, SignalMessage>> listeners = new ConcurrentHashMap<>();
			approval = new TunnelCommand.InteractiveApproval(prompt -> {
				assertNull(Vertx.currentContext(), "Terminal input must run off the Vert.x context");
				prompts.add(prompt);
				try {
					return answers.take();
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return null;
				}
			}, warnings::add, () -> { });
			sender = DataChannelManager.builder(vertx, signaling(alice.getId(), listeners))
					.userId(alice.getId()).deviceIdentity(alice).build();
			receiver = DataChannelManager.builder(vertx, signaling(bob.getId(), listeners))
					.userId(bob.getId()).deviceIdentity(bob)
					.iceServerProvider(() -> {
						iceRequests.incrementAndGet();
						return CompletableFuture.completedFuture(List.of());
					})
					.incomingOfferHandler(Tunnel.incomingOfferHandler(vertx, approval, accepted::complete))
					.build();
		}

		void awaitPrompt() throws Exception {
			String prompt = prompts.poll(5, TimeUnit.SECONDS);
			assertNotNull(prompt);
			assertTrue(prompt.contains(alice.getId().toString()), prompt);
			assertTrue(prompt.contains("127.0.0.1:8080"), prompt);
		}

		CompletableFuture<Tunnel> offer() {
			return Tunnel.openForward(vertx, sender, bob.getId(), TunnelEndpoint.ephemeralLocalhost(),
					TunnelEndpoint.localhost(8080));
		}

		@Override
		public void close() throws Exception {
			approval.close();
			try {
				CompletableFuture.allOf(sender.closeAll(), receiver.closeAll()).get(8, TimeUnit.SECONDS);
			} finally {
				vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
			}
		}

		private static SignalingChannel signaling(Id local, Map<Id, BiConsumer<Id, SignalMessage>> listeners) {
			return new SignalingChannel() {
				@Override
				public CompletableFuture<Void> send(Id peer, SignalMessage message) {
					BiConsumer<Id, SignalMessage> listener = listeners.get(peer);
					if (listener != null)
						listener.accept(local, message);
					return CompletableFuture.completedFuture(null);
				}

				@Override
				public AutoCloseable onMessage(BiConsumer<Id, SignalMessage> listener) {
					listeners.put(local, listener);
					return () -> listeners.remove(local, listener);
				}
			};
		}
	}
}
