package com.aerotrace.recovery.domain;

import static org.assertj.core.api.Assertions.assertThat;

import liquibase.ChecksumVersion;
import liquibase.change.CheckSum;
import liquibase.changelog.ChangeLogParameters;
import liquibase.changelog.ChangeSet;
import liquibase.parser.ChangeLogParserFactory;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ChangelogChecksumTest {

  private static final String CHANGELOG =
      "db/changelog/changes/011-case-trigger-and-resolution.sql";

  @ParameterizedTest
  @ValueSource(
      strings = {"9:128ff3fa7f51ba3a42a317e07b490c4c", "9:45cf71ffbe19c313dd86639568c2c853"})
  @DisplayName("A database that applied an earlier version of changeset 011 still validates")
  void earlierChecksumsAreAccepted(String applied) throws Exception {
    try (var resources = new ClassLoaderResourceAccessor()) {
      ChangeSet changeSet =
          ChangeLogParserFactory.getInstance()
              .getParser(CHANGELOG, resources)
              .parse(CHANGELOG, new ChangeLogParameters(), resources)
              .getChangeSets()
              .getFirst();

      assertThat(changeSet.isCheckSumValid(CheckSum.parse(applied))).isTrue();
      assertThat(changeSet.generateCheckSum(ChecksumVersion.latest()).toString())
          .isEqualTo("9:3e56f741fc47098ca6317601c0fc4b09");
    }
  }
}
