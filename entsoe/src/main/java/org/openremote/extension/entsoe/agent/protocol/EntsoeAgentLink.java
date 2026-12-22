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
package org.openremote.extension.entsoe.agent.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.openremote.model.asset.agent.AgentLink;

public class EntsoeAgentLink extends AgentLink<EntsoeAgentLink> {

  @NotNull @JsonPropertyDescription("Energy Identification Code of zone to fetch data for")
  @Pattern(regexp = "^\\d{2}[A-Z][A-Z0-9-]{12}[A-Z0-9]$") private String zone;

  public enum PriceUnit {
    @JsonProperty("MWh")
    MWH,
    @JsonProperty("kWh")
    KWH
  }

  @JsonPropertyDescription(
      "Store predicted prices per MWh (default) or per kWh in the source currency")
  private PriceUnit priceUnit;

  @Positive @JsonPropertyDescription(
      "Auction classification sequence; leave blank to omit the auction filter")
  private Integer classificationSequence;

  // For Hydrators
  public EntsoeAgentLink() {}

  public EntsoeAgentLink(String id) {
    super(id);
  }

  public Integer getClassificationSequence() {
    return classificationSequence;
  }

  public EntsoeAgentLink setClassificationSequence(Integer classificationSequence) {
    this.classificationSequence = classificationSequence;
    return this;
  }

  public String getZone() {
    return zone;
  }

  public EntsoeAgentLink setZone(String zone) {
    this.zone = zone;
    return this;
  }

  public PriceUnit getPriceUnit() {
    return priceUnit == null ? PriceUnit.MWH : priceUnit;
  }

  public EntsoeAgentLink setPriceUnit(PriceUnit priceUnit) {
    this.priceUnit = priceUnit;
    return this;
  }
}
