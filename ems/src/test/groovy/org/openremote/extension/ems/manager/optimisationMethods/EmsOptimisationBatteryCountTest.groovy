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
package org.openremote.extension.ems.manager.optimisationMethods

import org.openremote.container.timer.TimerService
import org.openremote.extension.ems.agent.EmsElectricityBatteryAsset
import org.openremote.extension.ems.agent.EmsEnergyOptimisationAsset
import org.openremote.extension.ems.manager.Services
import org.openremote.manager.asset.AssetStorageService
import org.openremote.manager.datapoint.AssetDatapointService
import org.openremote.manager.datapoint.AssetPredictedDatapointService
import org.openremote.model.datapoint.ValueDatapoint
import org.openremote.model.query.AssetQuery
import org.openremote.model.util.ValueUtil
import spock.lang.Specification

import java.time.LocalDate
import java.time.ZoneId

class EmsOptimisationBatteryCountTest extends Specification {

  private static final String ENERGY_OPTIMISATION_ASSET_ID = "id1"
  private static final String BATTERY_1_ID = "battery1"
  private static final String BATTERY_2_ID = "battery2"

  private static final long INTERVAL_MILLIS = 15 * 60 * 1000L
  private static final int TIMESTAMP_COUNT = 4
  private static final long NOW = LocalDate.of(2026, 10, 28)
  .atTime(12, 0)
  .atZone(ZoneId.systemDefault())
  .toInstant()
  .toEpochMilli()

  def optimisation
  EmsEnergyOptimisationAsset energyOptimisationAsset
  AssetPredictedDatapointService assetPredictedDatapointService
  Services services

  def setupSpec() {
    // Populates the asset model registry from this extension's own AssetModelProvider SPI
    // registration, which real asset construction needs.
    ValueUtil.initialise(null)
  }

  def setup() {
    optimisation = new EmsOptimisationBeta()
    energyOptimisationAsset = new EmsEnergyOptimisationAsset("Energy Optimisation")
    energyOptimisationAsset.setId(ENERGY_OPTIMISATION_ASSET_ID)
    assetPredictedDatapointService = Mock(AssetPredictedDatapointService)

    // Supply a constant power consumption forecast
    assetPredictedDatapointService.queryDatapoints(_, _, _) >> { String assetId, String attributeName, def query ->
      attributeName == EmsEnergyOptimisationAsset.POWER_CONSUMPTION.getName()
              ? consumptionForecast()
              : []
    }

    def timerService = Stub(TimerService) {
      getCurrentTimeMillis() >> NOW
    }
    def assetDatapointService = Stub(AssetDatapointService) {
      queryDatapoints(_, _, _) >> []
    }
    def assetStorageService = Stub(AssetStorageService) {
      findAll(_ as AssetQuery) >> []
    }

    services = Services.builder()
            .withTimerService(timerService)
            .withAssetPredictedDatapointService(assetPredictedDatapointService)
            .withAssetDatapointService(assetDatapointService)
            .withAssetStorageService(assetStorageService)
            .build()
  }

  def "forecast with 0 battery assets returns no targets and writes no forecasts"() {
    when:
    def targets = optimisation.batteryCalculateForecasts([], energyOptimisationAsset, services)

    then:
    targets.isEmpty()
    0 * assetPredictedDatapointService.updateValues(_, _, _)
  }

  def "forecast with 1 battery asset writes an energy level and power set-point forecast"() {
    given:
    def batteryAsset = battery(BATTERY_1_ID)

    when:
    def targets = optimisation.batteryCalculateForecasts([batteryAsset], energyOptimisationAsset, services)

    then: "the target is the current energy level because the forecast stays within battery limits"
    targets == [(BATTERY_1_ID): 50]

    and: "the energy level forecast starts after the current interval"
    1 * assetPredictedDatapointService.updateValues(BATTERY_1_ID,
            EmsElectricityBatteryAsset.ENERGY_LEVEL_PERCENTAGE.getName(), { List dps ->
              dps.collect { it.timestamp } == (1..<TIMESTAMP_COUNT).collect {
                NOW + it * INTERVAL_MILLIS
              } && dps.collect { it.value } == [50, 50, 50]
            })

    and: "the power set-point forecast covers every forecast interval"
    1 * assetPredictedDatapointService.updateValues(BATTERY_1_ID,
            EmsElectricityBatteryAsset.POWER_SETPOINT.getName(), { List dps ->
              dps.collect { it.timestamp } == (0..<TIMESTAMP_COUNT).collect {
                NOW + it * INTERVAL_MILLIS
              } && dps.collect { it.value } == [0.0d, 0.0d, 0.0d, 0.0d]
            })
  }

  def "forecast with 2 battery assets writes forecasts for both batteries"() {
    given:
    def batteryAssets = [battery(BATTERY_1_ID), battery(BATTERY_2_ID)]

    when:
    def targets = optimisation.batteryCalculateForecasts(batteryAssets, energyOptimisationAsset, services)

    then: "every battery gets a target that is calculated from its own interval lists"
    targets == [(BATTERY_1_ID): 50, (BATTERY_2_ID): 50]

    and: "both batteries get forecasts with one energy level entry per interval"
    1 * assetPredictedDatapointService.updateValues(BATTERY_1_ID,
            EmsElectricityBatteryAsset.ENERGY_LEVEL_PERCENTAGE.getName(), { List dps ->
              dps.size() == TIMESTAMP_COUNT - 1 && dps.every { it.value == 50 }
            })
    1 * assetPredictedDatapointService.updateValues(BATTERY_2_ID,
            EmsElectricityBatteryAsset.ENERGY_LEVEL_PERCENTAGE.getName(), { List dps ->
              dps.size() == TIMESTAMP_COUNT - 1 && dps.every { it.value == 50 }
            })

    and: "both batteries get a power set-point forecast"
    1 * assetPredictedDatapointService.updateValues(BATTERY_1_ID,
            EmsElectricityBatteryAsset.POWER_SETPOINT.getName(), { List dps ->
              dps.size() == TIMESTAMP_COUNT && dps.every { it.value == 0.0d }
            })
    1 * assetPredictedDatapointService.updateValues(BATTERY_2_ID,
            EmsElectricityBatteryAsset.POWER_SETPOINT.getName(), { List dps ->
              dps.size() == TIMESTAMP_COUNT && dps.every { it.value == 0.0d }
            })
  }

  private static List<ValueDatapoint<?>> consumptionForecast() {
    return (0..<TIMESTAMP_COUNT).collect {
      new ValueDatapoint<Double>(NOW + it * INTERVAL_MILLIS, 10.0d)
    }
  }

  private static EmsElectricityBatteryAsset battery(String id) {
    def batteryAsset = new EmsElectricityBatteryAsset(id)
    batteryAsset.setId(id)
    batteryAsset.setAllowCharging(true)
    batteryAsset.setAllowDischarging(true)
    batteryAsset.setChargeEfficiency(100)
    batteryAsset.setChargePowerMaximum(200.0d)
    batteryAsset.setDischargeEfficiency(100)
    batteryAsset.setDischargePowerMaximum(-200.0d)
    batteryAsset.setEnergyCapacity(425.0d)
    batteryAsset.setEnergyLevelPercentage(50.0d)
    batteryAsset.setEnergyLevelPercentageMaximum(95)
    batteryAsset.setEnergyLevelPercentageMinimum(20)
    return batteryAsset
  }
}
