/*
 * Copyright 2026, OpenRemote Inc.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.openremote.extension.ems.manager.gopacs

import org.openremote.container.timer.TimerService
import org.openremote.extension.ems.agent.EmsGOPACSAsset
import org.openremote.extension.ems.manager.gopacs.dto.AnnouncementDto
import org.openremote.extension.ems.manager.gopacs.dto.EanSolvingEffectivityDto
import org.openremote.extension.ems.manager.gopacs.dto.TimeSpanDto
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.model.Container
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

import jakarta.ws.rs.core.Response

import java.time.Instant
import java.util.concurrent.ScheduledExecutorService

/**
 * Covers which announcement {@link GOPACSRedispatchHandler#pollAndProcess} selects. GOPACS is
 * replaced by a subclass that serves fixed announcements and effectivity outcomes.
 */
class GOPACSRedispatchHandlerTest extends Specification {

  static final String ASSET_ID = "gopacsAsset1"
  static final String EAN = "871685920001768800"
  static final long NOW = 1_796_000_000_000L

  EmsGOPACSAsset asset
  List<AttributeEvent> sent
  FakeGopacsHandler handler

  def setupSpec() {
    // Asset construction needs the attribute descriptors of this extension's asset types.
    ValueUtil.initialise(null)
  }

  def setup() {
    asset = new EmsGOPACSAsset("gopacs").setId(ASSET_ID)
    sent = []
    def container = Stub(Container) {
      getConfig() >> [(GOPACSRedispatchHandler.GOPACS_REDISPATCH_API_KEY): "key"]
      getService(AssetProcessingService) >> Stub(AssetProcessingService) {
        sendAttributeEvent(_, _) >> { AttributeEvent event, String source -> sent << event }
      }
      getService(AssetStorageService) >> Stub(AssetStorageService) {
        find(ASSET_ID) >> { asset }
      }
      getService(AssetPredictedDatapointService) >> Stub(AssetPredictedDatapointService)
      getService(TimerService) >> Stub(TimerService) {
        getCurrentTimeMillis() >> NOW
      }
      getScheduledExecutor() >> Stub(ScheduledExecutorService)
    }
    handler = new FakeGopacsHandler(container)
  }

  def cleanup() {
    handler.stopPolling()
  }

  def "keeps the selected announcement while it is open and lists the EAN"() {
    given:
    selected("b")
    handler.announcements = [announcement("a"), announcement("b")]
    handler.effectivities = [a: listed(), b: listed()]

    when:
    handler.pollAndProcess()

    then:
    sentValue(EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID.name) == "b"
    handler.checked == ["b"]
  }

  def "selects another announcement once the selected one #reason"() {
    given:
    selected("b")
    handler.announcements = open.collect { announcement(it) }
    handler.effectivities = [a: listed(), b: new GOPACSRedispatchHandler.Effectivity.NotListed()]

    when:
    handler.pollAndProcess()

    then:
    sentValue(EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID.name) == "a"

    where:
    reason                    | open
    "closes"                  | ["a"]
    "no longer lists the EAN" | ["a", "b"]
  }

  def "keeps everything as is when the effectivity of the selected announcement cannot be checked"() {
    given:
    selected("b")
    handler.announcements = [announcement("a"), announcement("b")]
    handler.effectivities = [a: listed(), b: new GOPACSRedispatchHandler.Effectivity.Unavailable()]

    when:
    handler.pollAndProcess()

    then: "only the first sight of each announcement is recorded"
    sent*.name.unique() == [EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_HISTORY.name]
    handler.checked == ["b"]
  }

  def "without a selection a MANDATORY announcement wins over a VOLUNTARY one"() {
    given:
    handler.announcements = [announcement("a"), announcement("b", "MANDATORY")]
    handler.effectivities = [a: listed(), b: listed()]

    when:
    handler.pollAndProcess()

    then:
    sentValue(EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID.name) == "b"
  }

  def "a selected VOLUNTARY announcement is kept when a MANDATORY one opens"() {
    given:
    selected("a")
    handler.announcements = [announcement("a"), announcement("b", "MANDATORY")]
    handler.effectivities = [a: listed(), b: listed()]

    when:
    handler.pollAndProcess()

    then:
    sentValue(EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID.name) == "a"
  }

  def "skips announcements whose problem period has ended"() {
    // GOPACS keeps listing these as ANNOUNCEMENT_OPEN, but its effectivity endpoint answers
    // HTTP 400 MSG_PROBLEM_NOT_OPEN for them.
    given:
    handler.announcements = [
      endingAt("ended", NOW - 60_000),
      endingAt("endsNow", NOW),
      endingAt("ongoing", NOW + 60_000),
    ]
    handler.effectivities = [ongoing: listed()]

    when:
    handler.pollAndProcess()

    then:
    handler.checked == ["ongoing"]
  }

  def "skips announcements whose bidding window has ended"() {
    // Distro refuses orders after the bid validity end, so such an announcement cannot be ordered.
    given:
    handler.announcements = [
      biddingUntil("closed", NOW - 60_000),
      biddingUntil("closesNow", NOW),
      biddingUntil("open", NOW + 60_000),
      announcement("unknown"),
    ]
    handler.effectivities = [open: listed(), unknown: listed()]

    when:
    handler.pollAndProcess()

    then:
    handler.checked == ["open", "unknown"]
  }

  def "the EAN in #slices counts as listed under #expected"() {
    given:
    def effectivities = slices.collect { categories ->
      def slice = new EanSolvingEffectivityDto()
      slice.setEansByCategory(categories.collectEntries { [(it): [EAN] as Set] })
      slice
    }

    when:
    def effectivity = GOPACSRedispatchHandler.effectivityOf(EAN, effectivities)

    then:
    (effectivity instanceof GOPACSRedispatchHandler.Effectivity.Listed
            ? effectivity.category()
            : null) == expected

    where:
    slices                                            | expected
    [["BUY_LOW_SELL_HIGH"]]                           | "BUY_LOW_SELL_HIGH"
    [["BUY_NONE_SELL_NONE"]]                          | null
    [[]]                                              | null
    [["BUY_NONE_SELL_NONE"], ["BUY_HIGH_SELL_LOW"]]   | "BUY_HIGH_SELL_LOW"
    [["BUY_SOME_SELL_NONE"]]                          | null
  }

  def "the first effective span in time order decides, whatever order GOPACS returns them in"() {
    given:
    long hour = 3_600_000L
    def effectivities = [
      span(NOW + 2 * hour, NOW + 3 * hour, [BUY_LOW_SELL_HIGH: [EAN] as Set]),
      span(NOW, NOW + hour, [BUY_NONE_SELL_NONE: [EAN] as Set]),
      span(NOW + hour, NOW + 2 * hour, [BUY_HIGH_SELL_LOW: [EAN] as Set])
    ]

    expect:
    GOPACSRedispatchHandler.effectivityOf(EAN, effectivities).category() == "BUY_HIGH_SELL_LOW"
  }

  def "shows span times in Dutch time, whatever zone the server runs in"() {
    expect:
    GOPACSRedispatchHandler.PERIOD_FORMATTER.format(Instant.parse("2026-12-16T13:00:00Z")) == "2026-12-16 14:00"
    GOPACSRedispatchHandler.PERIOD_FORMATTER.format(Instant.parse("2026-07-01T13:00:00Z")) == "2026-07-01 15:00"
  }

  def "describes the category of the EAN per time span"() {
    given:
    def format = { long millis ->
      GOPACSRedispatchHandler.PERIOD_FORMATTER.format(Instant.ofEpochMilli(millis))
    }
    def effectivities = [
      span(NOW + 7_200_000, NOW + 10_800_000, [BUY_NONE_SELL_NONE: [EAN] as Set]),
      span(NOW + 3_600_000, NOW + 7_200_000, [BUY_HIGH_SELL_LOW: ["other"] as Set]),
      span(NOW, NOW + 3_600_000, [BUY_LOW_SELL_HIGH: [EAN] as Set]),
    ]

    expect: "in time order, without the span that does not list the EAN"
    GOPACSRedispatchHandler.describePeriods(EAN, effectivities) ==
            "${format(NOW)} - ${format(NOW + 3_600_000)}: BUY_LOW_SELL_HIGH\n" +
            "${format(NOW + 7_200_000)} - ${format(NOW + 10_800_000)}: BUY_NONE_SELL_NONE"
    GOPACSRedispatchHandler.describePeriods(EAN, []) == null
  }

  def "logs the HTTP status when the error body cannot be read"() {
    given: "a 503 without an entity stream, where RESTEasy throws on readEntity"
    def response = Stub(Response) {
      getStatus() >> 503
      readEntity(String) >> { throw new IllegalStateException("no entity stream") }
    }

    expect:
    GOPACSRedispatchHandler.describeError(response) == "HTTP 503"
  }

  def "logs the HTTP status with the start of the error body"() {
    given:
    def response = Stub(Response) {
      getStatus() >> 400
      readEntity(String) >> " " + "x" * 600 + "\n"
    }

    expect:
    GOPACSRedispatchHandler.describeError(response) == "HTTP 400: " + "x" * 500 + "..."
  }

  void selected(String announcementId) {
    asset.attributes.getOrCreate(EmsGOPACSAsset.REDISPATCH_ANNOUNCEMENT_ID).setValue(announcementId)
  }

  static AnnouncementDto announcement(String id, String complianceType = "VOLUNTARY") {
    def announcement = new AnnouncementDto()
    announcement.setId(id)
    announcement.setType(GOPACSRedispatchHandler.ANNOUNCEMENT_TYPE_CONGESTIONMANAGEMENT)
    announcement.setAnnouncementState(GOPACSRedispatchHandler.ANNOUNCEMENT_STATE_OPEN)
    announcement.setComplianceType(complianceType)
    return announcement
  }

  static AnnouncementDto endingAt(String id, long problemEnd) {
    def problemPeriod = new TimeSpanDto()
    problemPeriod.setStartTime(problemEnd - 3_600_000)
    problemPeriod.setEndTime(problemEnd)
    def announcement = announcement(id)
    announcement.setProblemPeriod(problemPeriod)
    return announcement
  }

  static AnnouncementDto biddingUntil(String id, long bidValidityEnd) {
    def bidValidityPeriod = new TimeSpanDto()
    bidValidityPeriod.setStartTime(bidValidityEnd - 3_600_000)
    bidValidityPeriod.setEndTime(bidValidityEnd)
    def announcement = announcement(id)
    announcement.setBidValidityPeriod(bidValidityPeriod)
    return announcement
  }

  static EanSolvingEffectivityDto span(long start, long end, Map<String, Set<String>> eansByCategory) {
    def during = new TimeSpanDto()
    during.setStartTime(start)
    during.setEndTime(end)
    def span = new EanSolvingEffectivityDto()
    span.setDuring(during)
    span.setEansByCategory(eansByCategory)
    return span
  }

  static GOPACSRedispatchHandler.Effectivity listed() {
    return new GOPACSRedispatchHandler.Effectivity.Listed("BUY_LOW_SELL_HIGH", [])
  }

  Object sentValue(String attributeName) {
    return sent.findAll { it.name == attributeName }.last().value.orElse(null)
  }

  static class FakeGopacsHandler extends GOPACSRedispatchHandler {
    List<AnnouncementDto> announcements = []
    Map<String, GOPACSRedispatchHandler.Effectivity> effectivities = [:]
    List<String> checked = []

    FakeGopacsHandler(Container container) {
      super(EAN, "master", ASSET_ID, container)
    }

    @Override
    protected List<AnnouncementDto> fetchAnnouncements() {
      return announcements
    }

    @Override
    protected GOPACSRedispatchHandler.Effectivity checkEanEffectivity(String announcementId) {
      checked << announcementId
      return effectivities[announcementId]
    }
  }
}
