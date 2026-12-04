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

import jakarta.xml.bind.annotation.XmlAccessType;
import jakarta.xml.bind.annotation.XmlAccessorType;
import jakarta.xml.bind.annotation.XmlElement;
import jakarta.xml.bind.annotation.XmlRootElement;
import java.math.BigDecimal;
import java.util.List;

@XmlRootElement(name = "Publication_MarketDocument", namespace = PublicationMarketDocument.NS)
@XmlAccessorType(XmlAccessType.FIELD)
public class PublicationMarketDocument {

  public static final String NS = "urn:iec62325.351:tc57wg16:451-3:publicationdocument:7:3";

  @XmlElement(name = "period.timeInterval", namespace = NS)
  private PeriodTimeInterval periodTimeInterval;

  @XmlElement(name = "TimeSeries", namespace = NS)
  private List<TimeSeries> timeSeries;

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class PeriodTimeInterval {
    @XmlElement(name = "start", namespace = NS)
    private String start;

    @XmlElement(name = "end", namespace = NS)
    private String end;

    public String getStart() {
      return start;
    }

    public String getEnd() {
      return end;
    }
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class TimeSeries {

    // A44 day-ahead prices are published per MWh, including when the unit is omitted.
    @XmlElement(name = "price_Measure_Unit.name", namespace = NS)
    private String priceMeasureUnit = "MWH";

    // ENTSO-E time series guide section 2: an omitted curve type defaults to A01.
    @XmlElement(name = "curveType", namespace = NS)
    private String curveType = "A01";

    @XmlElement(name = "Period", namespace = NS)
    private List<Period> periods;

    public String getPriceMeasureUnit() {
      return priceMeasureUnit;
    }

    public String getCurveType() {
      return curveType;
    }

    public List<Period> getPeriods() {
      return periods;
    }
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Period {

    @XmlElement(name = "timeInterval", namespace = NS)
    private PeriodTimeInterval timeInterval;

    @XmlElement(name = "resolution", namespace = NS)
    private String resolution; // e.g. PT15M

    @XmlElement(name = "Point", namespace = NS)
    private List<Point> points;

    public PeriodTimeInterval getTimeInterval() {
      return timeInterval;
    }

    public String getResolution() {
      return resolution;
    }

    public List<Point> getPoints() {
      return points;
    }
  }

  @XmlAccessorType(XmlAccessType.FIELD)
  public static class Point {

    @XmlElement(name = "position", namespace = NS)
    private Integer position;

    @XmlElement(name = "price.amount", namespace = NS)
    // Preserve malformed text: JAXB's BigDecimal binding can silently turn it into null,
    // making an invalid amount indistinguishable from an explicitly missing price.
    private String priceAmount;

    public Integer getPosition() {
      return position;
    }

    public BigDecimal getPriceAmount() {
      return priceAmount == null ? null : new BigDecimal(priceAmount.trim());
    }
  }

  public List<TimeSeries> getTimeSeries() {
    return timeSeries;
  }
}
