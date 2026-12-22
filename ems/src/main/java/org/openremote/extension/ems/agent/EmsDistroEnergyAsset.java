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
package org.openremote.extension.ems.agent;

import static org.openremote.model.Constants.*;

import jakarta.persistence.Entity;
import java.util.Optional;
import org.openremote.model.asset.Asset;
import org.openremote.model.asset.AssetDescriptor;
import org.openremote.model.attribute.MetaItem;
import org.openremote.model.value.AttributeDescriptor;
import org.openremote.model.value.MetaItemType;
import org.openremote.model.value.ValueDescriptor;
import org.openremote.model.value.ValueType;
import org.openremote.model.value.ValueType.ObjectMap;

@Entity
public class EmsDistroEnergyAsset extends Asset<EmsDistroEnergyAsset> {

  /**
   * Portfolio the day-ahead forecast is submitted under: the Distro portfolio followed by the
   * subportfolio, e.g. {@code slimstrandnet_telemetry_ami}.
   */
  public static final AttributeDescriptor<String> PORTFOLIO =
      new AttributeDescriptor<>("portfolio", ValueType.TEXT);

  /**
   * Client key for the day-ahead API, sent as the {@code x-client-key} header. Per asset, so each
   * realm brings its own Distro client.
   */
  public static final AttributeDescriptor<String> CLIENT_KEY =
      new AttributeDescriptor<>("clientKey", ValueType.TEXT, new MetaItem<>(MetaItemType.SECRET));

  /** When the last run that submitted at least one market day finished. */
  public static final AttributeDescriptor<Long> LAST_SUBMISSION =
      new AttributeDescriptor<>(
          "lastSubmission", ValueType.TIMESTAMP, new MetaItem<>(MetaItemType.READ_ONLY));

  /** Number of market days the last run submitted, i.e. the forecast horizon in days. */
  public static final AttributeDescriptor<Integer> DAYS_SUBMITTED =
      new AttributeDescriptor<>(
          "daysSubmitted", ValueType.POSITIVE_INTEGER, new MetaItem<>(MetaItemType.READ_ONLY));

  // --- GOPACS orders: configuration ---

  public static final AttributeDescriptor<Boolean> GOPACS_ENABLED =
      new AttributeDescriptor<>("gopacsEnabled", ValueType.BOOLEAN);

  /**
   * Portfolio GOPACS orders are placed under: the Distro portfolio alone, e.g. {@code
   * slimstrandnet}, as Distro identifies the entities within it by EAN.
   */
  public static final AttributeDescriptor<String> GOPACS_PORTFOLIO =
      new AttributeDescriptor<>("gopacsPortfolio", ValueType.TEXT);

  /** OAuth client ID for the GOPACS Connector API, provided by Distro. */
  public static final AttributeDescriptor<String> GOPACS_CLIENT_ID =
      new AttributeDescriptor<>("gopacsClientId", ValueType.TEXT);

  public static final AttributeDescriptor<String> GOPACS_CLIENT_SECRET =
      new AttributeDescriptor<>(
          "gopacsClientSecret", ValueType.TEXT, new MetaItem<>(MetaItemType.SECRET));

  // --- GOPACS orders: announcement inputs, copied from the EmsGOPACSAsset with the same parent ---

  public static final AttributeDescriptor<String> GOPACS_EAN =
      new AttributeDescriptor<>(
          "gopacsEan", ValueType.TEXT, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AttributeDescriptor<String> GOPACS_ANNOUNCEMENT_ID =
      new AttributeDescriptor<>(
          "gopacsAnnouncementId", ValueType.TEXT, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AttributeDescriptor<Long> GOPACS_START_TIME =
      new AttributeDescriptor<>(
          "gopacsStartTime", ValueType.TIMESTAMP, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AttributeDescriptor<Long> GOPACS_END_TIME =
      new AttributeDescriptor<>(
          "gopacsEndTime", ValueType.TIMESTAMP, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AttributeDescriptor<Long> GOPACS_BID_VALIDITY_END =
      new AttributeDescriptor<>(
          "gopacsBidValidityEnd", ValueType.TIMESTAMP, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AttributeDescriptor<String> GOPACS_EAN_EFFECTIVITY =
      new AttributeDescriptor<>(
          "gopacsEanEffectivity", ValueType.TEXT, new MetaItem<>(MetaItemType.READ_ONLY));

  // --- GOPACS orders: next order, pre-filled by the handler and operator-overridable ---

  public enum GopacsOrderTypeValueType {
    BUY,
    SELL
  }

  public static final ValueDescriptor<GopacsOrderTypeValueType> GOPACS_ORDER_TYPE_VALUE_TYPE =
      new ValueDescriptor<>("gopacsOrderTypeValueType", GopacsOrderTypeValueType.class);

  public static final AttributeDescriptor<GopacsOrderTypeValueType> GOPACS_ORDER_TYPE =
      new AttributeDescriptor<>("gopacsOrderType", GOPACS_ORDER_TYPE_VALUE_TYPE);

  public static final AttributeDescriptor<Double> GOPACS_ORDER_QUANTITY =
      new AttributeDescriptor<>("gopacsOrderQuantity", ValueType.NUMBER)
          .withUnits(UNITS_KILO, UNITS_WATT);

  public static final AttributeDescriptor<Double> GOPACS_ORDER_PRICE =
      new AttributeDescriptor<>("gopacsOrderPrice", ValueType.POSITIVE_NUMBER)
          .withUnits("EUR", UNITS_PER, UNITS_MEGA, UNITS_WATT, UNITS_HOUR);

  // --- GOPACS orders: operator actions, reset by the handler ---

  public static final AttributeDescriptor<Boolean> GOPACS_CONFIRM_ORDER =
      new AttributeDescriptor<>("gopacsConfirmOrder", ValueType.BOOLEAN);

  public static final AttributeDescriptor<Boolean> GOPACS_CANCEL_ORDERS =
      new AttributeDescriptor<>("gopacsCancelOrders", ValueType.BOOLEAN);

  // --- GOPACS orders: status ---

  /**
   * Orders still being tracked, keyed by reference. Final orders drop out once their trades are
   * recorded.
   */
  public static final AttributeDescriptor<ObjectMap> GOPACS_ORDERS =
      new AttributeDescriptor<>(
          "gopacsOrders", ValueType.JSON_OBJECT, new MetaItem<>(MetaItemType.READ_ONLY));

  /** One data point per order action and status change. */
  public static final AttributeDescriptor<ObjectMap> GOPACS_ORDER_HISTORY =
      new AttributeDescriptor<>(
          "gopacsOrderHistory",
          ValueType.JSON_OBJECT,
          new MetaItem<>(MetaItemType.READ_ONLY),
          new MetaItem<>(MetaItemType.STORE_DATA_POINTS));

  /** One data point per order with trades: its reference and all of its trades. */
  public static final AttributeDescriptor<ObjectMap> GOPACS_SETTLEMENT_HISTORY =
      new AttributeDescriptor<>(
          "gopacsSettlementHistory",
          ValueType.JSON_OBJECT,
          new MetaItem<>(MetaItemType.READ_ONLY),
          new MetaItem<>(MetaItemType.STORE_DATA_POINTS));

  /** When the tracked orders were last synced with Distro. */
  public static final AttributeDescriptor<Long> GOPACS_LAST_SYNC =
      new AttributeDescriptor<>(
          "gopacsLastSync", ValueType.TIMESTAMP, new MetaItem<>(MetaItemType.READ_ONLY));

  public static final AssetDescriptor<EmsDistroEnergyAsset> DESCRIPTOR =
      new AssetDescriptor<>("transmission-tower", null, EmsDistroEnergyAsset.class);

  protected EmsDistroEnergyAsset() {}

  public EmsDistroEnergyAsset(String name) {
    super(name);
  }

  public Optional<String> getPortfolio() {
    return getAttributes().getValue(PORTFOLIO);
  }

  public void setPortfolio(String portfolio) {
    getAttributes().getOrCreate(PORTFOLIO).setValue(portfolio);
  }

  public Optional<String> getClientKey() {
    return getAttributes().getValue(CLIENT_KEY);
  }

  public EmsDistroEnergyAsset setClientKey(String clientKey) {
    getAttributes().getOrCreate(CLIENT_KEY).setValue(clientKey);
    return this;
  }

  // --- GOPACS getters ---

  public Optional<Boolean> getGopacsEnabled() {
    return getAttributes().getValue(GOPACS_ENABLED);
  }

  public Optional<String> getGopacsPortfolio() {
    return getAttributes().getValue(GOPACS_PORTFOLIO);
  }

  public Optional<String> getGopacsClientId() {
    return getAttributes().getValue(GOPACS_CLIENT_ID);
  }

  public Optional<String> getGopacsClientSecret() {
    return getAttributes().getValue(GOPACS_CLIENT_SECRET);
  }

  public Optional<String> getGopacsEan() {
    return getAttributes().getValue(GOPACS_EAN);
  }

  public Optional<String> getGopacsAnnouncementId() {
    return getAttributes().getValue(GOPACS_ANNOUNCEMENT_ID);
  }

  public Optional<Long> getGopacsStartTime() {
    return getAttributes().getValue(GOPACS_START_TIME);
  }

  public Optional<Long> getGopacsEndTime() {
    return getAttributes().getValue(GOPACS_END_TIME);
  }

  public Optional<Long> getGopacsBidValidityEnd() {
    return getAttributes().getValue(GOPACS_BID_VALIDITY_END);
  }

  public Optional<String> getGopacsEanEffectivity() {
    return getAttributes().getValue(GOPACS_EAN_EFFECTIVITY);
  }

  public Optional<GopacsOrderTypeValueType> getGopacsOrderType() {
    return getAttributes().getValue(GOPACS_ORDER_TYPE);
  }

  public Optional<Double> getGopacsOrderQuantity() {
    return getAttributes().getValue(GOPACS_ORDER_QUANTITY);
  }

  public Optional<Double> getGopacsOrderPrice() {
    return getAttributes().getValue(GOPACS_ORDER_PRICE);
  }

  public Optional<ObjectMap> getGopacsOrders() {
    return getAttributes().getValue(GOPACS_ORDERS);
  }

  // --- GOPACS setters ---

  public EmsDistroEnergyAsset setGopacsEnabled(Boolean enabled) {
    getAttributes().getOrCreate(GOPACS_ENABLED).setValue(enabled);
    return this;
  }

  public EmsDistroEnergyAsset setGopacsPortfolio(String portfolio) {
    getAttributes().getOrCreate(GOPACS_PORTFOLIO).setValue(portfolio);
    return this;
  }

  public EmsDistroEnergyAsset setGopacsClientId(String clientId) {
    getAttributes().getOrCreate(GOPACS_CLIENT_ID).setValue(clientId);
    return this;
  }

  public EmsDistroEnergyAsset setGopacsClientSecret(String clientSecret) {
    getAttributes().getOrCreate(GOPACS_CLIENT_SECRET).setValue(clientSecret);
    return this;
  }

  public EmsDistroEnergyAsset setGopacsOrderPrice(Double price) {
    getAttributes().getOrCreate(GOPACS_ORDER_PRICE).setValue(price);
    return this;
  }
}
