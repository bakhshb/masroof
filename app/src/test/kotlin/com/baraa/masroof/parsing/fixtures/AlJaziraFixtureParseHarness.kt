package com.baraa.masroof.parsing.fixtures

import com.baraa.masroof.testsupport.parsedDetails
import com.baraa.masroof.testsupport.EngineFixtureParser
import com.baraa.masroof.parsing.model.SmsParseInput
import com.baraa.masroof.parsing.repository.ParsedEventRecord
import java.time.Instant

/**
 * Parses on-disk Bank AlJazira fixtures through the production pipeline for
 * dashboard and integration characterization tests.
 */
object AlJaziraFixtureParseHarness {
    private val pipeline = EngineFixtureParser()

    fun load(id: String): AlJaziraFixture =
        AlJaziraFixtureLoader.loadAllFromClasspath().first { it.id == id }

    fun parseRecord(
        fixture: AlJaziraFixture,
        receivedAt: Instant = Instant.parse("2026-08-10T00:00:00Z"),
    ): ParsedEventRecord {
        val result = pipeline.parse(
            SmsParseInput(
                rawSmsId = fixture.id,
                sender = fixture.sender,
                body = fixture.body,
                receivedAt = receivedAt,
            ),
        )
        return ParsedEventRecord(event = result.event, details = result.parsedDetails())
    }

    fun parseRecord(
        id: String,
        receivedAt: Instant = Instant.parse("2026-08-10T00:00:00Z"),
    ): ParsedEventRecord = parseRecord(load(id), receivedAt)
}
