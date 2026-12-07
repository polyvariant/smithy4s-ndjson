/*
 * Copyright 2026 Polyvariant
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.polyvariant.ndjson.http4s

import org.http4s.MediaType
import org.polyvariant.ndjson.ServerSentEvents
import smithy4s.schema.Primitive
import smithy4s.schema.Schema

/** How a `@streaming` member is carried on the wire.
  *
  * Smithy restricts `@streaming` to `:is(blob, union)`, and this protocol reads that distinction as
  * the choice of framing — identically in both directions, so an operation streams the same way in
  * as it does out:
  *
  *   - a `@streaming blob` is the body verbatim, labelled with its `@mediaType` if it has one and
  *     `application/octet-stream` otherwise — unless an output sets its `Content-Type` member;
  *   - a `@streaming union` is one JSON value per line, `application/x-ndjson`;
  *   - a `@streaming union` marked `@serverSentEvents` is one event per value, `text/event-stream`.
  *
  * Nothing else can reach here: a `@streaming` list or string is rejected by Smithy itself, before
  * codegen runs.
  */
private sealed trait StreamFraming[A] extends Product with Serializable {

  def mediaType: MediaType =
    this match {
      case StreamFraming.Raw(_, _, contentType) => contentType
      case StreamFraming.Ndjson()               => Ndjson.mediaType
      case StreamFraming.Sse(_)                 => Sse.mediaType
    }

}

private object StreamFraming {

  /** A `@streaming blob`: raw bytes, with the newtype codegen gave its element type.
    *
    * Both directions are needed — `wrap` to hand a request body to the impl, `unwrap` to write an
    * impl's stream back out as a response body. `contentType` only labels those bytes, it never
    * changes how they are framed, and an output's `Content-Type` member that is set labels them
    * instead.
    */
  final case class Raw[A](wrap: Byte => A, unwrap: A => Byte, contentType: MediaType)
    extends StreamFraming[A]

  /** A `@streaming union`: newline-delimited JSON, encoded by the ordinary payload codecs. */
  final case class Ndjson[A]() extends StreamFraming[A]

  /** A `@streaming union` marked `@serverSentEvents`: one server-sent event per value, encoded by
    * the ordinary payload codecs, then an event with the `terminator` as its data, if any.
    */
  final case class Sse[A](terminator: Option[String]) extends StreamFraming[A]

  /** Reads the framing off a streamed member's element schema.
    *
    * A `@streaming blob` codegens to a `Newtype[Byte]` (`bijection(byte, ...)`), so a bijection
    * over a byte primitive is how a blob presents itself here; anything else is a union, which is
    * the only other shape `@streaming` admits, framed as server-sent events when the union carries
    * `@serverSentEvents`.
    *
    * Matching the primitive's own tag is what makes this typecheck without a cast: `Primitive` is a
    * GADT, so matching `PByte` refines the bijection's source type to `Byte` within the branch.
    */
  def fromSchema[A](schema: Schema[A]): StreamFraming[A] =
    schema match {
      case Schema.BijectionSchema(Schema.PrimitiveSchema(_, _, Primitive.PByte), bijection) =>
        Raw(bijection.apply, bijection.from, mediaTypeOf(schema))
      case _ =>
        schema
          .hints
          .get(ServerSentEvents)
          .fold[StreamFraming[A]](Ndjson())(sse => Sse(sse.terminator))
    }

  /** The blob's own `@mediaType`, which is how Smithy describes what a blob contains.
    *
    * Smithy's `MediaTypeValidator` rejects a malformed value before codegen ever runs, so the
    * fallback only covers a value http4s happens to parse more strictly than Smithy does.
    */
  private def mediaTypeOf[A](schema: Schema[A]): MediaType =
    schema
      .hints
      .get(smithy.api.MediaType)
      .flatMap(mediaType => MediaType.parse(mediaType.value).toOption)
      .getOrElse(MediaType.application.`octet-stream`)

}
