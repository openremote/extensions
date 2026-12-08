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
import org.openremote.extension.ems.manager.gopacs.dto.TimeSpanDto
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.model.Container
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

import jakarta.ws.rs.core.Response

import java.util.concurrent.ScheduledExecutorService

/**
 * Exercises announcement selection in {@link GOPACSRedispatchHandler#pollAndProcess}. The HTTP calls
 * are replaced by a recording subclass, so the tests control what GOPACS returns and see which
 * announcements reach the effectivity endpoint.
 */
class GOPACSRedispatchHandlerTest extends Specification {

  static final String ASSET_ID = "gopacsAsset1"
  static final String EAN = "871234567890123456"
  static final long NOW = 1_796_000_000_000L

  RecordingRedispatchHandler handler

  def setupSpec() {
    // Asset construction needs the asset model registry, which a plain Specification lacks.
    ValueUtil.initialise(null)
  }

  def setup() {
    def asset = new EmsGOPACSAsset("GOPACS")
    asset.setId(ASSET_ID)
    def container = Stub(Container) {
      getConfig() >> [(GOPACSRedispatchHandler.GOPACS_REDISPATCH_API_KEY): "api-key"]
      getService(AssetProcessingService) >> Stub(AssetProcessingService)
      getService(AssetStorageService) >> Stub(AssetStorageService) {
        find(ASSET_ID) >> asset
      }
      getService(AssetPredictedDatapointService) >> Stub(AssetPredictedDatapointService)
      getService(TimerService) >> Stub(TimerService) {
        getCurrentTimeMillis() >> NOW
      }
      getScheduledExecutor() >> Stub(ScheduledExecutorService)
    }
    handler = new RecordingRedispatchHandler(EAN, "master", ASSET_ID, container)
  }

  def cleanup() {
    handler.client.close()
  }

  def "skips announcements whose problem period has ended"() {
    // GOPACS keeps listing these as ANNOUNCEMENT_OPEN, but its effectivity endpoint answers
    // HTTP 400 MSG_PROBLEM_NOT_OPEN for them.
    given:
    handler.announcements = [
      announcement("ended", NOW - 60_000),
      announcement("endsNow", NOW),
      announcement("ongoing", NOW + 60_000),
    ]

    when:
    handler.pollAndProcess()

    then:
    handler.checkedIds == ["ongoing"]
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

  static AnnouncementDto announcement(String id, long problemEnd) {
    def problemPeriod = new TimeSpanDto()
    problemPeriod.setStartTime(problemEnd - 3_600_000)
    problemPeriod.setEndTime(problemEnd)
    def announcement = new AnnouncementDto()
    announcement.setId(id)
    announcement.setType(GOPACSRedispatchHandler.ANNOUNCEMENT_TYPE_CONGESTIONMANAGEMENT)
    announcement.setAnnouncementState(GOPACSRedispatchHandler.ANNOUNCEMENT_STATE_OPEN)
    announcement.setProblemPeriod(problemPeriod)
    return announcement
  }

  static class RecordingRedispatchHandler extends GOPACSRedispatchHandler {
    List<AnnouncementDto> announcements = []
    List<String> checkedIds = []

    RecordingRedispatchHandler(
    String contractedEan, String realm, String assetId, Container container) {
      super(contractedEan, realm, assetId, container)
    }

    @Override
    protected List<AnnouncementDto> fetchAnnouncements() {
      return announcements
    }

    @Override
    protected EanEffectivityResult checkEanEffectivity(String announcementId) {
      checkedIds << announcementId
      return null
    }
  }
}
