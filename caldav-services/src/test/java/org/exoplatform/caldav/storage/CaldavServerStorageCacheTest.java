/*
 * Copyright (C) 2026 eXo Platform SAS.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.exoplatform.caldav.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import org.exoplatform.caldav.dao.CaldavServerDAO;
import org.exoplatform.caldav.entity.CaldavServerEntity;
import org.exoplatform.caldav.model.CaldavServer;
import org.exoplatform.caldav.model.MirrorTargetKind;
import org.exoplatform.caldav.model.ServerQuirkDirection;
import org.exoplatform.caldav.service.CaldavServerQuirkService;
import org.exoplatform.caldav.service.CaldavServerService;
import org.exoplatform.caldav.utils.ServerQuirkSummary.Observation;
import org.exoplatform.caldav.utils.ServerQuirkSummary.Retention;
import org.exoplatform.commons.file.services.FileService;
import org.exoplatform.upload.UploadService;

/**
 * The cache of the server list, against a real cache manager and Spring's own
 * cache and transaction proxies (EXO-98441): mocks cannot see a cache.
 */
public class CaldavServerStorageCacheTest {

  private static final long                  TODAY = 20330L;

  private AnnotationConfigApplicationContext context;

  private CaldavServerStorage                storage;

  private CaldavServerDAO                    dao;

  private Database                           database;

  private FakeTransactionManager             transactionManager;

  /** The name of the one row, as its writer and as every other reader see it. */
  static class Database {

    private String  committed = "Old";

    private String  written;

    private boolean readByAnother;

    private boolean empty;

    private String visibleName() {
      return written == null || readByAnother ? committed : written;
    }
  }

  /**
   * A transaction manager with a transaction's life and no database: Spring's
   * synchronizations fire as they do in production.
   */
  static class FakeTransactionManager extends AbstractPlatformTransactionManager {

    private static final long serialVersionUID = 1L;

    private final Database    database;

    private Runnable          beforeTheCommitIsVisible;

    private boolean           active;

    FakeTransactionManager(Database database) {
      this.database = database;
    }

    @Override
    protected Object doGetTransaction() {
      return new Object();
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return active;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      active = true;
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      if (beforeTheCommitIsVisible != null) {
        beforeTheCommitIsVisible.run();
      }
      if (database.written != null) {
        database.committed = database.written;
        database.written = null;
      }
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      database.written = null;
    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) {
      // The outer transaction of these tests rolls back on its own status
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
      active = false;
    }
  }

  @Configuration
  @EnableCaching
  @EnableTransactionManagement
  static class CacheConfiguration {

    @Bean
    CacheManager cacheManager() {
      return new ConcurrentMapCacheManager(CaldavServerStorage.CACHE_NAME);
    }

    @Bean
    Database database() {
      return new Database();
    }

    @Bean
    FakeTransactionManager transactionManager(Database database) {
      return new FakeTransactionManager(database);
    }

    @Bean
    CaldavServerDAO caldavServerDAO() {
      return mock(CaldavServerDAO.class);
    }

    @Bean
    FileService fileService() {
      return mock(FileService.class);
    }

    @Bean
    UploadService uploadService() {
      return mock(UploadService.class);
    }

    @Bean
    CaldavServerStorage caldavServerStorage() {
      return new CaldavServerStorage();
    }
  }

  @BeforeEach
  public void boot() {
    context = new AnnotationConfigApplicationContext(CacheConfiguration.class);
    storage = context.getBean(CaldavServerStorage.class);
    dao = context.getBean(CaldavServerDAO.class);
    database = context.getBean(Database.class);
    transactionManager = context.getBean(FakeTransactionManager.class);
    when(dao.findAll(any(Sort.class))).thenAnswer(call -> database.empty ? List.of() : List.of(row()));
    when(dao.findById(7L)).thenAnswer(call -> Optional.of(row()));
    when(dao.save(any(CaldavServerEntity.class))).thenAnswer(call -> {
      CaldavServerEntity entity = call.getArgument(0);
      if (entity.getId() == null) {
        entity.setId(8L);
      }
      database.written = entity.getName();
      return entity;
    });
  }

  @AfterEach
  public void shutdown() {
    context.close();
  }

  /** The table is read once for any number of reads. */
  @Test
  public void twoReadsReadTheTableOnce() {
    assertEquals("Old", storage.getServers().get(0).getName());
    assertEquals("Old", storage.getServers().get(0).getName());

    verify(dao, times(1)).findAll(any(Sort.class));
  }

  /**
   * The load is single-flight: on the platform's cache this is also what keeps a
   * list read before a drop from being written after it.
   */
  @Test
  public void theListIsLoadedSingleFlight() throws NoSuchMethodException {
    assertTrue(CaldavServerStorage.class.getMethod("getServers").getAnnotation(Cacheable.class).sync());
  }

  /** A registry with no server is an answer too, kept as any other. */
  @Test
  public void theEmptyListIsKept() {
    database.empty = true;

    assertTrue(storage.getServers().isEmpty());
    assertTrue(storage.getServers().isEmpty());

    verify(dao, times(1)).findAll(any(Sort.class));
  }

  /** Every write of a row drops the list, which the next read loads again. */
  @Test
  public void everyWriteOfARowDropsTheList() {
    Map<String, Runnable> writes = new LinkedHashMap<>();
    writes.put("create", () -> storage.createServer(server(0, "New"), "agenda.caldavCalendar"));
    writes.put("seed", () -> storage.createSeedServer(server(0, "New"), "agenda.caldavCalendar"));
    writes.put("update", () -> storage.updateServer(server(7, "New")));
    writes.put("delete", () -> storage.deleteServer(7L));
    writes.put("foreign writer", () -> storage.mergeForeignWriter(7L, "other.example.org", TODAY, 30L));
    writes.put("observed quirk",
               () -> storage.mergeObservedQuirks(7L,
                                                 Map.of(Observation.of(ServerQuirkDirection.DROPPED, "CONFERENCE"), 1L),
                                                 retention()));

    writes.forEach((name, write) -> {
      storage.getServers();
      clearInvocations(dao);
      write.run();
      storage.getServers();
      storage.getServers();
      verify(dao, times(1).description(name)).findAll(any(Sort.class));
    });
  }

  /** The sweep's two merges, when they have nothing to write, leave the list. */
  @Test
  public void aMergeThatWritesNothingKeepsTheList() {
    storage.getServers();

    storage.mergeForeignWriter(7L, null, TODAY, 30L);
    storage.mergeObservedQuirks(7L, Map.of(), retention());
    storage.getServers();

    verify(dao, times(1)).findAll(any(Sort.class));
  }

  /**
   * A read made between the write and the commit sees the former rows: the list
   * it loads is not kept past the commit.
   */
  @Test
  public void aReadMadeBeforeTheCommitDoesNotKeepTheFormerList() {
    storage.getServers();
    transactionManager.beforeTheCommitIsVisible = () -> {
      database.readByAnother = true;
      assertEquals("Old", storage.getServers().get(0).getName());
      database.readByAnother = false;
    };

    storage.updateServer(server(7, "New"));

    assertEquals("New", storage.getServers().get(0).getName());
  }

  /** The writing transaction reads its own write, and a rollback keeps none of it. */
  @Test
  public void aRolledBackWriteIsReadByItsTransactionThenForgotten() {
    storage.getServers();
    TransactionTemplate transaction = new TransactionTemplate(transactionManager);

    assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status -> {
      storage.updateServer(server(7, "New"));
      assertEquals("New", storage.getServers().get(0).getName());
      throw new IllegalStateException("rolled back");
    }));

    assertEquals("Old", storage.getServers().get(0).getName());
  }

  /**
   * The service decorates the registrations it hands out, on copies: what the
   * cache holds is what was read, for the next reader.
   */
  @Test
  public void whatAReaderChangesIsNotSeenByTheNextOne() {
    CaldavServerQuirkService quirkService = mock(CaldavServerQuirkService.class);
    when(quirkService.decorate(any())).thenAnswer(call -> {
      CaldavServer server = call.getArgument(0);
      server.setName(server.getName() + " decorated");
      return server;
    });
    CaldavServerService service = new CaldavServerService();
    ReflectionTestUtils.setField(service, "caldavServerStorage", storage);
    ReflectionTestUtils.setField(service, "caldavServerQuirkService", quirkService);

    assertEquals("Old decorated", service.getServers().get(0).getName());
    assertEquals("Old decorated", service.getServers().get(0).getName());
    assertEquals("Old", storage.getServers().get(0).getName());
    assertEquals("https://seven/", service.getServers().get(0).getServerUrl());

    verify(dao, times(1)).findAll(any(Sort.class));
  }

  private CaldavServerEntity row() {
    return new CaldavServerEntity(7L, "agenda.caldavCalendar.7", database.visibleName(), null, "https://seven/", true, null,
                                  null, true, null, null, null, null, null, "DEDICATED_CALENDAR", null, null, "CALDAV");
  }

  private static CaldavServer server(long id, String name) {
    return new CaldavServer(id, null, name, null, "https://seven/", true, null, null, null, null, true, null, null, null, null,
                            null, MirrorTargetKind.DEDICATED_CALENDAR, null, null, null);
  }

  private static Retention retention() {
    return new Retention(Set.of(), Set.of(), 1L, 30L, TODAY);
  }
}
