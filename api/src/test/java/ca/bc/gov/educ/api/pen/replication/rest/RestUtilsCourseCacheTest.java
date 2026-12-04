package ca.bc.gov.educ.api.pen.replication.rest;

import ca.bc.gov.educ.api.pen.replication.properties.ApplicationProperties;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.assertj.core.api.Assertions.assertThat;

public class RestUtilsCourseCacheTest {
  private static final String ORIGINAL = "[{\"courseID\":\"863959\",\"externalCode\":\"MATH 12\"}]";
  private static final String UPDATED = "[{\"courseID\":\"863959\",\"externalCode\":\"MATH 11\"},"
      + "{\"courseID\":\"864491\",\"externalCode\":\"EN 12\"}]";

  private ClientResponse response(String body) {
    return ClientResponse.create(HttpStatus.OK)
        .header("Content-Type", MediaType.APPLICATION_JSON_VALUE).body(body).build();
  }

  private RestUtils restUtils(WebClient client) {
    var properties = new ApplicationProperties();
    properties.setCoregApiURL("http://coreg.test");
    return new RestUtils(null, client, properties);
  }

  @Test
  public void readersKeepOldSnapshotUntilRefreshCompletes() throws Exception {
    var requests = new AtomicInteger();
    var refreshStarted = new CountDownLatch(1);
    var releaseRefresh = new CountDownLatch(1);
    var client = WebClient.builder().exchangeFunction(request -> Mono.fromCallable(() -> {
      if (requests.incrementAndGet() == 1) {
        return response(ORIGINAL);
      }
      refreshStarted.countDown();
      if (!releaseRefresh.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting to release refresh");
      }
      return response(UPDATED);
    })).build();
    var cache = restUtils(client);
    cache.populateCoregMap();
    var executor = Executors.newFixedThreadPool(2);
    try {
      var refresh = executor.submit(cache::populateCoregMap);
      assertThat(refreshStarted.await(5, TimeUnit.SECONDS)).isTrue();
      // Reads must complete while the HTTP refresh is still blocked.
      var read = executor.submit(() -> cache.getCoreg39CourseByID("863959").orElseThrow().getExternalCode());
      assertThat(read.get(2, TimeUnit.SECONDS)).isEqualTo("MATH 12");
      assertThat(cache.getCoreg39CourseByID("864491")).isEmpty();
      assertThat(requests.get()).isEqualTo(2);
      releaseRefresh.countDown();
      refresh.get(5, TimeUnit.SECONDS);
      assertThat(cache.getCoreg39CourseByID("863959").orElseThrow().getExternalCode()).isEqualTo("MATH 11");
      assertThat(cache.getCoreg39CourseByID("864491")).isPresent();
    } finally {
      releaseRefresh.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  public void failedOrEmptyRefreshRetainsPreviousCourses() {
    var nextResponse = new AtomicReference<>(response(ORIGINAL));
    var cache = restUtils(WebClient.builder().exchangeFunction(request -> Mono.just(nextResponse.get())).build());
    cache.populateCoregMap();
    nextResponse.set(ClientResponse.create(HttpStatus.SERVICE_UNAVAILABLE).build());
    cache.populateCoregMap();
    assertThat(cache.getCoreg39CourseByID("863959")).isPresent();
    nextResponse.set(response("[]"));
    cache.populateCoregMap();
    assertThat(cache.getCoreg39CourseByID("863959")).isPresent();
    // Invalid data must not publish a partly constructed replacement either.
    nextResponse.set(response("[{\"courseID\":\"864491\"},{\"externalCode\":\"BAD\"}]"));
    cache.populateCoregMap();
    assertThat(cache.getCoreg39CourseByID("863959")).isPresent();
    assertThat(cache.getCoreg39CourseByID("864491")).isEmpty();
  }

  @Test
  public void concurrentColdReadersShareSuccessfulLoad() throws Exception {
    var requests = new AtomicInteger();
    var loadStarted = new CountDownLatch(1);
    var releaseLoad = new CountDownLatch(1);
    var secondReaderThread = new AtomicReference<Thread>();
    var cache = restUtils(WebClient.builder().exchangeFunction(request -> Mono.fromCallable(() -> {
      requests.incrementAndGet();
      loadStarted.countDown();
      if (!releaseLoad.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting to release load");
      }
      return response(ORIGINAL);
    })).build());
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first = executor.submit(() -> cache.getCoreg39CourseByID("863959"));
      assertThat(loadStarted.await(5, TimeUnit.SECONDS)).isTrue();
      var cacheLock = (ReentrantReadWriteLock) ReflectionTestUtils.getField(cache, "coregLock");
      assertThat(cacheLock).isNotNull();
      var second = executor.submit(() -> {
        secondReaderThread.set(Thread.currentThread());
        return cache.getCoreg39CourseByID("863959");
      });
      // Prove the second reader observed the empty cache and is waiting for the first load.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while ((secondReaderThread.get() == null || !cacheLock.hasQueuedThread(secondReaderThread.get()))
          && System.nanoTime() < deadline) {
        LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
      }
      assertThat(secondReaderThread.get()).isNotNull();
      assertThat(cacheLock.hasQueuedThread(secondReaderThread.get())).isTrue();
      releaseLoad.countDown();
      assertThat(first.get(5, TimeUnit.SECONDS)).isPresent();
      assertThat(second.get(5, TimeUnit.SECONDS)).isPresent();
      assertThat(requests.get()).isEqualTo(1);
    } finally {
      releaseLoad.countDown();
      executor.shutdownNow();
    }
  }
}
