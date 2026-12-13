/*
 * Copyright 2016 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License
 */
package dev.failsafe;

import dev.failsafe.spi.*;
import dev.failsafe.testing.Testing;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

@Test
public class AsyncExecutionTest extends Testing {
  Function<AsyncExecutionInternal<Object>, CompletableFuture<ExecutionResult<Object>>> innerFn = Functions.getPromise(
    ctx -> null, null);
  ConnectException e = new ConnectException();
  AsyncExecutionInternal<Object> exec;
  FailsafeFuture<Object> future;
  Callable<Object> callable;
  Scheduler scheduler;

  @BeforeMethod
  @SuppressWarnings("unchecked")
  void beforeMethod() {
    scheduler = mock(Scheduler.class);
    when(scheduler.schedule(any(Callable.class), anyLong(), any(TimeUnit.class))).thenReturn(
      new DefaultScheduledFuture<>());
    future = mock(FailsafeFuture.class);
    callable = mock(Callable.class);
  }

  public void testCompleteForNoResult() {
    // Given
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.ofDefaults()), scheduler, future, true, innerFn);

    // When
    exec.preExecute();
    exec.complete();

    // Then
    assertEquals(exec.getAttemptCount(), 1);
    assertEquals(exec.getExecutionCount(), 1);
    assertTrue(exec.isComplete());
    assertNull(exec.getLastResult());
    assertNull(exec.getLastException());
    verify(future).completeResult(ExecutionResult.none());
  }

  public void testRetryForResult() {
    // Given retry for null
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.builder().handleResult(null).build()), scheduler, future,
      true, innerFn);

    // When / Then
    exec.preExecute();
    exec.recordResult(null);
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.recordResult(null);
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.recordResult(1);
    assertTrue(exec.isComplete());

    // Then
    assertEquals(exec.getAttemptCount(), 3);
    assertEquals(exec.getExecutionCount(), 3);
    assertTrue(exec.isComplete());
    assertEquals(exec.getLastResult(), 1);
    assertNull(exec.getLastException());
    verifyScheduler(2);
    verify(future).completeResult(ExecutionResult.success(1));
  }

  public void testRetryForThrowable() {
    // Given retry on IllegalArgumentException
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.builder().handle(IllegalArgumentException.class).build()),
      scheduler, future, true, innerFn);

    // When / Then
    exec.preExecute();
    exec.recordException(new IllegalArgumentException());
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.recordException(e);
    assertTrue(exec.isComplete());

    // Then
    assertEquals(exec.getAttemptCount(), 2);
    assertEquals(exec.getExecutionCount(), 2);
    assertTrue(exec.isComplete());
    assertNull(exec.getLastResult());
    assertEquals(exec.getLastException(), e);
    verifyScheduler(1);
    verify(future).completeResult(ExecutionResult.exception(e));
  }

  public void testRetryForResultAndThrowable() {
    // Given retry for null
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.builder().withMaxAttempts(10).handleResult(null).build()),
      scheduler, future, true, innerFn);

    // When / Then
    exec.preExecute();
    exec.recordResult(null);
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.record(null, null);
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.record(1, new IllegalArgumentException());
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.record(1, null);
    assertTrue(exec.isComplete());

    // Then
    assertEquals(exec.getAttemptCount(), 4);
    assertEquals(exec.getExecutionCount(), 4);
    assertTrue(exec.isComplete());
    assertEquals(exec.getLastResult(), 1);
    assertNull(exec.getLastException());
    verifyScheduler(3);
    verify(future).completeResult(ExecutionResult.success(1));
  }

  public void testGetAttemptCount() {
    // Given
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.ofDefaults()), scheduler, future, true, innerFn);

    // When
    exec.preExecute();
    exec.recordException(e);
    exec = exec.copy();
    exec.preExecute();
    exec.recordException(e);

    // Then
    assertEquals(exec.getAttemptCount(), 2);
    assertEquals(exec.getExecutionCount(), 2);
  }

  @Test(expectedExceptions = IllegalStateException.class)
  public void shouldThrowOnRetryWhenAlreadyComplete() {
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.ofDefaults()), scheduler, future, true, innerFn);
    exec.complete();
    exec.preExecute();
    exec.recordException(e);
  }

  public void testCompleteOrRetry() {
    // Given retry on IllegalArgumentException
    exec = new AsyncExecutionImpl<>(Arrays.asList(RetryPolicy.ofDefaults()), scheduler, future, true, innerFn);

    // When / Then
    exec.preExecute();
    exec.record(null, e);
    assertFalse(exec.isComplete());
    exec = exec.copy();
    exec.preExecute();
    exec.record(null, null);

    // Then
    assertEquals(exec.getAttemptCount(), 2);
    assertEquals(exec.getExecutionCount(), 2);
    assertTrue(exec.isComplete());
    assertNull(exec.getLastResult());
    assertNull(exec.getLastException());
    verifyScheduler(1);
    verify(future).completeResult(ExecutionResult.none());
  }

  public void shouldThrowOnConcurrentRecord() throws Exception {
    AtomicInteger attempts = new AtomicInteger(0);
    AtomicInteger illegalStateCount = new AtomicInteger(0);
    CountDownLatch threadsDone = new CountDownLatch(2);
    RetryPolicy<String> policy = RetryPolicy.<String>builder()
      .handleResult("retry")
      .withMaxRetries(1)
      .build();

    CompletableFuture<String> cf = Failsafe.with(policy).getAsyncExecution(execution -> {
      int attempt = attempts.incrementAndGet();
      if (attempt == 1) {
        CyclicBarrier startGate = new CyclicBarrier(2);
        Runnable task = () -> {
          try {
            startGate.await();
            execution.recordResult("retry");
          } catch (IllegalStateException expected) {
            illegalStateCount.incrementAndGet();
          } catch (Exception ex) {
            throw new RuntimeException(ex);
          } finally {
            threadsDone.countDown();
          }
        };
        new Thread(task, "async-record-1").start();
        new Thread(task, "async-record-2").start();
      } else {
        execution.recordResult("done");
      }
    });

    assertEquals(cf.get(), "done");
    assertTrue(threadsDone.await(5, TimeUnit.SECONDS));
    assertEquals(illegalStateCount.get(), 1);
    assertEquals(attempts.get(), 2);
  }

  public void shouldThrowOnConcurrentCompleteAndRecord() throws Exception {
    AtomicInteger illegalStateCount = new AtomicInteger(0);
    CountDownLatch threadsDone = new CountDownLatch(2);
    CompletableFuture<Void> cf = Failsafe.none().getAsyncExecution(execution -> {
      CyclicBarrier startGate = new CyclicBarrier(2);
      new Thread(() -> {
        try {
          startGate.await();
          execution.complete();
        } catch (IllegalStateException expected) {
          illegalStateCount.incrementAndGet();
        } catch (Exception ex) {
          throw new RuntimeException(ex);
        } finally {
          threadsDone.countDown();
        }
      }, "async-complete").start();
      new Thread(() -> {
        try {
          startGate.await();
          execution.recordResult(null);
        } catch (IllegalStateException expected) {
          illegalStateCount.incrementAndGet();
        } catch (Exception ex) {
          throw new RuntimeException(ex);
        } finally {
          threadsDone.countDown();
        }
      }, "async-record").start();
    });

    cf.get();
    assertTrue(threadsDone.await(5, TimeUnit.SECONDS));
    assertEquals(illegalStateCount.get(), 1);
  }

  private void verifyScheduler(int executions) {
    verify(scheduler, times(executions)).schedule(any(Callable.class), any(Long.class), any(TimeUnit.class));
  }
}