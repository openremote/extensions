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

import static org.openremote.container.web.WebTargetBuilder.createClient;
import static org.openremote.model.syslog.SyslogCategory.PROTOCOL;
import static org.openremote.model.util.MapAccess.getInteger;

import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriBuilder;
import jakarta.xml.bind.JAXBContext;
import jakarta.xml.bind.Unmarshaller;
import java.io.InterruptedIOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import org.jboss.resteasy.client.jaxrs.ResteasyClient;
import org.openremote.agent.protocol.AbstractProtocol;
import org.openremote.model.Container;
import org.openremote.model.asset.agent.ConnectionStatus;
import org.openremote.model.attribute.Attribute;
import org.openremote.model.attribute.AttributeEvent;
import org.openremote.model.attribute.AttributeRef;
import org.openremote.model.datapoint.ValueDatapoint;
import org.openremote.model.datapoint.query.AssetDatapointAllQuery;
import org.openremote.model.syslog.SyslogCategory;

public class EntsoeProtocol extends AbstractProtocol<EntsoeAgent, EntsoeAgentLink> {

  private static final Logger LOG = SyslogCategory.getLogger(PROTOCOL, EntsoeProtocol.class);
  private static final DateTimeFormatter PERIOD_FORMATTER =
      DateTimeFormatter.ofPattern("yyyyMMddHHmm").withZone(ZoneId.of("UTC"));
  private static final DateTimeFormatter ENTSOE_DATETIME_FORMATTER =
      new DateTimeFormatterBuilder()
          .appendPattern("yyyy-MM-dd'T'HH:mm")
          .optionalStart()
          .appendPattern(":ss")
          .optionalEnd()
          .appendOffsetId()
          .toFormatter();
  public static final String PROTOCOL_DISPLAY_NAME = "ENTSO-E";
  private static final String OR_ENTSOE_READ_TIMEOUT_MILLIS = "OR_ENTSOE_READ_TIMEOUT_MILLIS";
  private static final int CONNECTION_POOL_SIZE = 10;
  private static final AtomicReference<ResteasyClient> client = new AtomicReference<>();
  private static final JAXBContext PUBLICATION_MARKET_DOCUMENT_CONTEXT =
      createPublicationMarketDocumentContext();
  private static final ThreadLocal<Unmarshaller> PUBLICATION_UNMARSHALLER =
      ThreadLocal.withInitial(EntsoeProtocol::createPublicationUnmarshaller);
  private static final ThreadLocal<XMLInputFactory> XML_INPUT_FACTORY =
      ThreadLocal.withInitial(EntsoeProtocol::createSecureXmlInputFactory);

  // Initial delay to allow system to populate agent links
  private static final int INITIAL_POLLING_DELAY_MILLIS = 3000; // 3 seconds
  private static final int DEFAULT_POLLING_MILLIS = 3600000; // 1 hour

  protected ScheduledFuture<?> pollingFuture;

  public EntsoeProtocol(EntsoeAgent agent) {
    super(agent);
  }

  @Override
  protected void doStart(Container container) throws Exception {
    initClient(container.getConfig());

    setConnectionStatus(ConnectionStatus.CONNECTING);

    if (agent.getSecurityToken().isEmpty()) {
      setConnectionStatus(ConnectionStatus.ERROR);
      LOG.warning("Security token is not set");
      return;
    }

    if (!healthCheck()) {
      setConnectionStatus(ConnectionStatus.ERROR);
      return;
    }

    restartPollingWithInitialDelay();

    setConnectionStatus(ConnectionStatus.CONNECTED);
  }

  @Override
  protected void doStop(Container container) throws Exception {
    // Cancel the polling task
    if (pollingFuture != null) {
      pollingFuture.cancel(true);
    }
  }

  @Override
  protected void doLinkAttribute(String assetId, Attribute<?> attribute, EntsoeAgentLink agentLink)
      throws RuntimeException {
    if (!attribute.getType().getType().isAssignableFrom(BigDecimal.class)
        && !attribute.getType().getType().isAssignableFrom(Double.class)) {
      LOG.warning(
          "Linked attribute "
              + attribute.getName()
              + " of asset "
              + assetId
              + " not of supported type. Predicted data points will still be generated but inconsistent behavior could occur.");
    }
    restartPollingWithInitialDelay();
  }

  @Override
  protected void doUnlinkAttribute(
      String assetId, Attribute<?> attribute, EntsoeAgentLink agentLink) {
    // Do nothing, attributes that have been unlinked will not be processed anymore when we next
    // trigger
  }

  protected synchronized void restartPollingWithInitialDelay() {
    if (scheduledExecutorService == null) {
      return;
    }

    if (pollingFuture != null) {
      pollingFuture.cancel(false);
    }

    int pollingMillis = agent.getPollingMillis().orElse(DEFAULT_POLLING_MILLIS);
    pollingFuture =
        scheduledExecutorService.scheduleAtFixedRate(
            this::runScheduledUpdate,
            INITIAL_POLLING_DELAY_MILLIS,
            pollingMillis,
            TimeUnit.MILLISECONDS);
  }

  protected void runScheduledUpdate() {
    try {
      updateAllLinkedAttributes();
    } catch (RuntimeException e) {
      LOG.log(Level.WARNING, e, () -> "Scheduled ENTSO-E polling failed; keeping schedule active");
    }
  }

  @Override
  protected void doLinkedAttributeWrite(
      EntsoeAgentLink agentLink, AttributeEvent event, Object processedValue) {
    // If some external source wants to write the current value of the attribute, we're OK with that
    // and relay the event with AgentService as source so it goes through.
    assetService.sendAttributeEvent(event);
  }

  @Override
  public String getProtocolName() {
    return PROTOCOL_DISPLAY_NAME;
  }

  @Override
  public String getProtocolInstanceUri() {
    return "https://transparency.entsoe.eu/";
  }

  protected void updateAllLinkedAttributes() {
    LOG.fine("Updating all linked attributes with pricing information from ENTSO-E");

    if (getLinkedAttributes().isEmpty()) {
      LOG.fine("No linked attributes found, skipping pricing data update");
      return;
    }

    Map<PriceRequest, List<Map.Entry<AttributeRef, Attribute>>> attributesByRequest =
        collectLinkedAttributesByRequest();

    attributesByRequest.forEach(
        (request, linkedAttributes) -> {
          PublicationMarketDocument document =
              fetchPricingInformation(
                  buildApiUrl(request.zone(), request.classificationSequence()));
          applyPricingInformation(request.zone(), document, linkedAttributes);
        });
  }

  protected record PriceRequest(String zone, Integer classificationSequence) {}

  protected Map<PriceRequest, List<Map.Entry<AttributeRef, Attribute>>>
      collectLinkedAttributesByRequest() {
    Map<PriceRequest, List<Map.Entry<AttributeRef, Attribute>>> attributesByRequest =
        new LinkedHashMap<>();

    getLinkedAttributes()
        .forEach(
            (attributeRef, attribute) -> {
              EntsoeAgentLink agentLink = agent.getAgentLink(attribute);
              PriceRequest request =
                  new PriceRequest(agentLink.getZone(), agentLink.getClassificationSequence());
              attributesByRequest
                  .computeIfAbsent(request, ignored -> new ArrayList<>())
                  .add(Map.entry(attributeRef, attribute));
            });

    return attributesByRequest;
  }

  protected void applyPricingInformation(
      String zone,
      PublicationMarketDocument document,
      List<Map.Entry<AttributeRef, Attribute>> linkedAttributesForZone) {
    if (document == null) {
      linkedAttributesForZone.forEach(
          entry ->
              LOG.warning(
                  () ->
                      "No ENTSO-E publication document returned for attribute: "
                          + entry.getKey()
                          + " in zone: "
                          + zone));
      return;
    }

    DecodedPublication decoded = decodePublication(document);
    if (decoded.values().isEmpty()) {
      linkedAttributesForZone.forEach(
          entry ->
              LOG.warning(
                  () ->
                      "No datapoints built from ENTSO-E publication document for attribute: "
                          + entry.getKey()
                          + " in zone: "
                          + zone));
      return;
    }

    linkedAttributesForZone.forEach(
        entry -> {
          AttributeRef attributeRef = entry.getKey();
          Attribute attribute = entry.getValue();
          LOG.fine("Updating pricing information data for attribute " + attribute.getName());
          List<ValueDatapoint<?>> updates =
              decoded.pricesFor(agent.getAgentLink(attribute).getPriceUnit());
          if (!decoded.gaps().isEmpty()) {
            long nowMillis = timerService.getCurrentTimeMillis();
            // Gaps have no declared resolution. Invalidate existing timestamps without inventing a
            // grid.
            for (TimeRange gap : decoded.gaps()) {
              long from = Math.max(nowMillis, gap.start());
              if (from >= gap.end()) {
                continue;
              }
              predictedDatapointService
                  .queryDatapoints(
                      attributeRef.getId(),
                      attributeRef.getName(),
                      new AssetDatapointAllQuery(from, gap.end() - 1))
                  .stream()
                  .filter(point -> point.getValue() != null)
                  .forEach(point -> updates.add(new ValueDatapoint<>(point.getTimestamp(), null)));
            }
          }
          predictedDatapointService.updateValues(
              attributeRef.getId(), attributeRef.getName(), updates);
        });
  }

  protected String buildApiUrl(String zone, Integer classificationSequence) {
    String securityToken =
        agent
            .getSecurityToken()
            .orElseThrow(() -> new IllegalStateException("Security token is not set"));
    String baseUrl = agent.getBaseURL().orElse("https://web-api.tp.entsoe.eu/api");
    Instant start = timerService.getNow();
    Instant end = start.plus(1, ChronoUnit.DAYS);

    UriBuilder builder =
        UriBuilder.fromUri(baseUrl)
            .queryParam("documentType", "A44")
            .queryParam("contract_MarketAgreement.type", "A01")
            .queryParam("periodStart", PERIOD_FORMATTER.format(start))
            .queryParam("periodEnd", PERIOD_FORMATTER.format(end))
            .queryParam("in_Domain", zone)
            .queryParam("out_Domain", zone)
            .queryParam("securityToken", securityToken);
    if (classificationSequence != null) {
      builder.queryParam(
          "classificationSequence_AttributeInstanceComponent.position", classificationSequence);
    }
    return builder.build().toString();
  }

  /**
   * Perform a health check by sending a request to the ENTSO-E API
   *
   * @return true if the health check is successful, false otherwise
   */
  protected boolean healthCheck() {
    String apiUrl = buildApiUrl("10YBE----------2", null);
    try (Response response =
        client.get().target(apiUrl).request(jakarta.ws.rs.core.MediaType.APPLICATION_XML).get()) {
      if (response.getStatus() != 200) {
        LOG.warning("ENTSO-E health check received HTTP " + response.getStatus());
        return false;
      } else {
        return true;
      }
    } catch (Exception e) {
      logRequestFailure("ENTSO-E health check", e);
      return false;
    }
  }

  /**
   * Fetch the pricing data from the ENTSO-E API for the given API URL
   *
   * @param apiUrl the API URL
   * @return the PublicationMarketDocument from the API
   */
  protected PublicationMarketDocument fetchPricingInformation(String apiUrl) {
    try (Response response =
        client.get().target(apiUrl).request(javax.ws.rs.core.MediaType.APPLICATION_XML).get()) {
      if (response.getStatus() == 200) {
        String responseXml = response.readEntity(String.class);
        EntsoeXmlMeta xmlMeta = parseEntsoeXmlMeta(responseXml);

        if ("Publication_MarketDocument".equals(xmlMeta.rootElement)) {
          return unmarshalPublicationMarketDocument(responseXml);
        }

        if ("Acknowledgement_MarketDocument".equals(xmlMeta.rootElement)) {
          String reason = xmlMeta.reasonText != null ? xmlMeta.reasonText : "no reason provided";
          LOG.info("No ENTSO-E pricing data available: " + reason);
          return null;
        }

        LOG.warning("Unsupported ENTSO-E response XML root element: " + xmlMeta.rootElement);
        return null;
      } else if (response.getStatus() == 401) {
        LOG.warning(
            "API request was unauthorized, either the security token is invalid or does not provide access to the API");
        return null;
      } else {
        LOG.warning("API request failed with status: " + response.getStatus());
        return null;
      }
    } catch (Exception e) {
      logRequestFailure("ENTSO-E price document request", e);
      return null;
    }
  }

  private static void logRequestFailure(String operation, Exception failure) {
    Throwable cause = failure;
    while (cause.getCause() != null && !(cause instanceof InterruptedIOException)) {
      cause = cause.getCause();
    }
    if (cause instanceof SocketTimeoutException
        && "Read timed out".equalsIgnoreCase(cause.getMessage())) {
      LOG.warning(
          operation
              + " timed out waiting for response data. Configure the read timeout with "
              + OR_ENTSOE_READ_TIMEOUT_MILLIS
              + ".");
      LOG.log(Level.FINE, failure, () -> operation + " read timeout");
    } else {
      LOG.log(Level.WARNING, failure, () -> operation + " failed");
    }
  }

  protected static XMLInputFactory createSecureXmlInputFactory() {
    try {
      XMLInputFactory factory = XMLInputFactory.newFactory();
      factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
      factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
      factory.setXMLResolver((publicId, systemId, baseUri, namespace) -> null);
      return factory;
    } catch (Exception e) {
      throw new IllegalStateException("Failed to initialize secure XMLInputFactory", e);
    }
  }

  protected static JAXBContext createPublicationMarketDocumentContext() {
    try {
      return JAXBContext.newInstance(PublicationMarketDocument.class);
    } catch (Exception e) {
      throw new IllegalStateException(
          "Failed to initialize PublicationMarketDocument JAXB context", e);
    }
  }

  protected static Unmarshaller createPublicationUnmarshaller() {
    try {
      return PUBLICATION_MARKET_DOCUMENT_CONTEXT.createUnmarshaller();
    } catch (Exception e) {
      throw new IllegalStateException(
          "Failed to initialize PublicationMarketDocument unmarshaller", e);
    }
  }

  protected PublicationMarketDocument unmarshalPublicationMarketDocument(String xml)
      throws Exception {
    XMLStreamReader reader = XML_INPUT_FACTORY.get().createXMLStreamReader(new StringReader(xml));
    try {
      return (PublicationMarketDocument) PUBLICATION_UNMARSHALLER.get().unmarshal(reader);
    } finally {
      reader.close();
    }
  }

  protected EntsoeXmlMeta parseEntsoeXmlMeta(String xml) throws Exception {
    XMLStreamReader reader = XML_INPUT_FACTORY.get().createXMLStreamReader(new StringReader(xml));
    String rootElement = null;
    StringBuilder reasonTextBuilder = new StringBuilder();
    boolean inReason = false;
    boolean inReasonText = false;

    try {
      while (reader.hasNext()) {
        int event = reader.next();

        if (event == XMLStreamConstants.START_ELEMENT) {
          String localName = reader.getLocalName();
          if (rootElement == null) {
            rootElement = localName;
          }
          if ("Reason".equals(localName)) {
            inReason = true;
          } else if (inReason && "text".equals(localName)) {
            inReasonText = true;
          }
        } else if (event == XMLStreamConstants.CHARACTERS && inReasonText) {
          String text = reader.getText();
          if (text != null) {
            reasonTextBuilder.append(text);
          }
        } else if (event == XMLStreamConstants.END_ELEMENT) {
          String localName = reader.getLocalName();
          if ("text".equals(localName)) {
            inReasonText = false;
          } else if ("Reason".equals(localName)) {
            inReason = false;
          }
        }
      }
    } finally {
      reader.close();
    }

    String reasonText = reasonTextBuilder.toString().replaceAll("\\s+", " ").trim();
    if (reasonText.isEmpty()) {
      reasonText = null;
    }

    return new EntsoeXmlMeta(rootElement, reasonText);
  }

  protected static class EntsoeXmlMeta {
    protected final String rootElement;
    protected final String reasonText;

    protected EntsoeXmlMeta(String rootElement, String reasonText) {
      this.rootElement = rootElement;
      this.reasonText = reasonText;
    }
  }

  protected List<ValueDatapoint<?>> buildPredictedDatapoints(PublicationMarketDocument document) {
    return new ArrayList<>(decodePublication(document).values());
  }

  private DecodedPublication decodePublication(PublicationMarketDocument document) {
    List<ValueDatapoint<BigDecimal>> values = new ArrayList<>();
    List<TimeRange> coverage = new ArrayList<>();
    boolean complete = true;
    long nowMillis = timerService.getCurrentTimeMillis();
    if (document.getTimeSeries() == null || document.getTimeSeries().isEmpty()) {
      return new DecodedPublication(values, List.of());
    }

    for (PublicationMarketDocument.TimeSeries timeSeries : document.getTimeSeries()) {
      String sourceUnit = timeSeries.getPriceMeasureUnit();
      if (!"MWH".equals(sourceUnit)) {
        LOG.warning(
            "Skipping ENTSO-E time series with unsupported price unit: '" + sourceUnit + "'");
        complete = false;
        continue;
      }

      String curveType = timeSeries.getCurveType();
      if (!"A01".equals(curveType) && !"A03".equals(curveType)) {
        LOG.warning(
            "Skipping ENTSO-E time series with unsupported curve type: '" + curveType + "'");
        complete = false;
        continue;
      }

      if (timeSeries.getPeriods() == null || timeSeries.getPeriods().isEmpty()) {
        complete = false;
        continue;
      }

      for (PublicationMarketDocument.Period period : timeSeries.getPeriods()) {
        if (period == null || period.getPoints() == null || period.getPoints().isEmpty()) {
          complete = false;
          continue;
        }

        PublicationMarketDocument.PeriodTimeInterval timeInterval = period.getTimeInterval();
        if (timeInterval == null
            || timeInterval.getStart() == null
            || timeInterval.getEnd() == null
            || period.getResolution() == null) {
          LOG.warning("Skipping ENTSO-E period without its own start, end, or resolution");
          complete = false;
          continue;
        }

        final Instant start;
        final Instant end;
        final Duration resolution;
        final long intervalCount;
        try {
          start = parseEntsoeInstant(timeInterval.getStart());
          end = parseEntsoeInstant(timeInterval.getEnd());
          resolution = Duration.parse(period.getResolution());
          if (!end.isAfter(start) || resolution.isZero() || resolution.isNegative()) {
            LOG.warning("Skipping ENTSO-E period with non-positive duration or resolution");
            complete = false;
            continue;
          }
          Duration duration = Duration.between(start, end);
          intervalCount = duration.dividedBy(resolution);
          if (intervalCount == 0 || !resolution.multipliedBy(intervalCount).equals(duration)) {
            LOG.warning(
                "Skipping ENTSO-E period whose duration is not a multiple of its resolution");
            complete = false;
            continue;
          }
        } catch (Exception e) {
          LOG.log(Level.WARNING, e, () -> "Could not parse ENTSO-E timeseries time data");
          complete = false;
          continue;
        }

        if (!hasValidPeriodPositions(period.getPoints(), curveType, intervalCount)) {
          complete = false;
          continue;
        }
        // Validate every price before recording coverage or emitting any part of the period.
        // Only an absent amount means unavailable; malformed amounts reject the period.
        try {
          for (PublicationMarketDocument.Point point : period.getPoints()) {
            point.getPriceAmount();
          }
        } catch (NumberFormatException e) {
          LOG.warning("Skipping ENTSO-E period with malformed price amount");
          complete = false;
          continue;
        }
        coverage.add(new TimeRange(start.toEpochMilli(), end.toEpochMilli()));
        List<PublicationMarketDocument.Point> points =
            period.getPoints().stream()
                .sorted(Comparator.comparingInt(PublicationMarketDocument.Point::getPosition))
                .toList();

        if ("A03".equals(curveType)) {
          addVariableBlockDatapoints(points, start, end, resolution, nowMillis, values);
          continue;
        }

        // Persist explicit unavailability so a later publication can clear stale prices.
        points.forEach(
            point -> {
              long timestamp =
                  start.plus(resolution.multipliedBy(point.getPosition() - 1L)).toEpochMilli();
              if (timestamp >= nowMillis) {
                values.add(new ValueDatapoint<>(timestamp, point.getPriceAmount()));
              }
            });
      }
    }

    values.sort(Comparator.comparingLong(ValueDatapoint::getTimestamp));
    return new DecodedPublication(values, complete ? findPeriodGaps(coverage) : List.of());
  }

  private record TimeRange(long start, long end) {}

  private record DecodedPublication(List<ValueDatapoint<BigDecimal>> values, List<TimeRange> gaps) {
    private List<ValueDatapoint<?>> pricesFor(EntsoeAgentLink.PriceUnit unit) {
      if (unit == EntsoeAgentLink.PriceUnit.MWH) {
        return new ArrayList<>(values);
      }
      List<ValueDatapoint<?>> prices = new ArrayList<>(values.size());
      for (ValueDatapoint<BigDecimal> point : values) {
        BigDecimal perMWh = point.getValue();
        prices.add(
            new ValueDatapoint<>(
                point.getTimestamp(), perMWh == null ? null : perMWh.movePointLeft(3)));
      }
      return prices;
    }
  }

  private List<TimeRange> findPeriodGaps(List<TimeRange> coverage) {
    List<TimeRange> gaps = new ArrayList<>();
    coverage.sort(Comparator.comparingLong(TimeRange::start));
    if (coverage.isEmpty()) {
      return gaps;
    }
    long coveredEnd = coverage.get(0).end();
    for (int i = 1; i < coverage.size(); i++) {
      TimeRange interval = coverage.get(i);
      if (interval.start() > coveredEnd) {
        gaps.add(new TimeRange(coveredEnd, interval.start()));
      }
      // Include coverage from every series, merging adjacent and overlapping periods.
      coveredEnd = Math.max(coveredEnd, interval.end());
    }
    return gaps;
  }

  protected boolean hasValidPeriodPositions(
      List<PublicationMarketDocument.Point> points, String curveType, long intervalCount) {
    Set<Integer> positions = new HashSet<>();
    for (PublicationMarketDocument.Point point : points) {
      Integer position = point != null ? point.getPosition() : null;
      if (position == null
          || position < 1
          || position > intervalCount
          || !positions.add(position)) {
        LOG.warning("Skipping ENTSO-E period with missing, duplicate, or out-of-range positions");
        return false;
      }
    }

    if (!positions.contains(1)) {
      LOG.warning("Skipping ENTSO-E period without position 1");
      return false;
    }
    // Unique positions in [1, intervalCount] cover A01 completely only when all are present.
    if ("A01".equals(curveType) && positions.size() != intervalCount) {
      LOG.warning("Skipping incomplete ENTSO-E A01 period");
      return false;
    }
    return true;
  }

  protected void addVariableBlockDatapoints(
      List<PublicationMarketDocument.Point> points,
      Instant start,
      Instant end,
      Duration resolution,
      long nowMillis,
      List<? super ValueDatapoint<BigDecimal>> values) {
    // Expand unavailable blocks as nulls too, replacing any previously stored prices.
    for (int i = 0; i < points.size(); i++) {
      PublicationMarketDocument.Point point = points.get(i);
      Instant blockStart = start.plus(resolution.multipliedBy(point.getPosition() - 1L));
      Instant blockEnd =
          i + 1 < points.size()
              ? start.plus(resolution.multipliedBy(points.get(i + 1).getPosition() - 1L))
              : end;
      for (Instant time = blockStart; time.isBefore(blockEnd); time = time.plus(resolution)) {
        long timestamp = time.toEpochMilli();
        if (timestamp >= nowMillis) {
          values.add(new ValueDatapoint<>(timestamp, point.getPriceAmount()));
        }
      }
    }
  }

  protected Instant parseEntsoeInstant(String value) {
    try {
      return Instant.parse(value);
    } catch (Exception ignored) {
      return OffsetDateTime.parse(value, ENTSOE_DATETIME_FORMATTER).toInstant();
    }
  }

  protected static void initClient(Map<String, String> config) {
    synchronized (client) {
      if (client.get() == null) {
        client.set(createEntsoeClient(config));
      }
    }
  }

  private static ResteasyClient createEntsoeClient(Map<String, String> config) {
    var executor = org.openremote.container.Container.SCHEDULED_EXECUTOR;
    if (config.containsKey(OR_ENTSOE_READ_TIMEOUT_MILLIS)) {
      int readTimeoutMillis = getInteger(config, OR_ENTSOE_READ_TIMEOUT_MILLIS, 0);
      if (readTimeoutMillis > 0) {
        return createClient(executor, CONNECTION_POOL_SIZE, readTimeoutMillis, null);
      }
      LOG.warning(
          OR_ENTSOE_READ_TIMEOUT_MILLIS
              + " must be a positive integer. Using the default read timeout.");
    }
    return createClient(executor);
  }
}
