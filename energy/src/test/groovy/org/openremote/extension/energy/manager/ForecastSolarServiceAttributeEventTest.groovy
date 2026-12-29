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
package org.openremote.extension.energy.manager

import org.jboss.resteasy.client.jaxrs.ResteasyWebTarget
import org.openremote.extension.energy.model.ElectricityProducerSolarAsset
import org.openremote.manager.asset.AssetProcessingService
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.model.attribute.AttributeEvent
import org.openremote.model.geo.GeoJSONPoint
import org.openremote.model.util.UniqueIdentifierGenerator
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

class ForecastSolarServiceAttributeEventTest extends Specification {

  def setupSpec() {
    // Populates the asset model registry from this extension's own AssetModelProvider SPI
    // registration, which real asset construction needs.
    ValueUtil.initialise(null)
  }

  def "a #attribute.name event is skipped while the enabled asset is not registered yet"() {
    given: "a solar asset that has the forecast enabled in storage"
    def asset = new ElectricityProducerSolarAsset("SolarAsset")
    asset.setId(UniqueIdentifierGenerator.generateId())
    asset.setPanelAzimuth(0)
    asset.setPanelPitch(30)
    asset.setPowerExportMax(2.5)
    asset.setLocation(new GeoJSONPoint(9.195295, 48.787418))
    asset.setIncludeForecastSolarService(true)

    and: "a service that has not handled the event that registers the asset"
    def service = new ForecastSolarService()
    service.assetStorageService = Stub(AssetStorageService) {
      find(asset.id) >> asset
    }
    service.assetProcessingService = Mock(AssetProcessingService)
    service.assetPredictedDatapointService = Mock(AssetPredictedDatapointService)
    service.forecastSolarTarget = Mock(ResteasyWebTarget)

    when: "an attribute event that affects the forecast is processed"
    service.processElectricityProducerSolarAssetAttributeEvent(new AttributeEvent(asset.id, attribute, value))

    then: "the event is left to the pending registration"
    noExceptionThrown()
    0 * service.forecastSolarTarget._
    0 * service.assetProcessingService._
    0 * service.assetPredictedDatapointService._

    where:
    attribute                                      | value
    ElectricityProducerSolarAsset.PANEL_AZIMUTH    | 90
    ElectricityProducerSolarAsset.PANEL_PITCH      | 45
    ElectricityProducerSolarAsset.POWER_EXPORT_MAX | 5.0d
    ElectricityProducerSolarAsset.LOCATION         | new GeoJSONPoint(4.47, 51.92)
  }
}
