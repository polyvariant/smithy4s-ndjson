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

import cats.data.Kleisli
import cats.data.OptionT
import cats.effect.Concurrent
import cats.syntax.all.*
import fs2.Stream
import org.http4s.Header
import org.http4s.Headers
import org.http4s.HttpApp
import org.http4s.HttpRoutes
import org.http4s.Request
import org.http4s.Response
import org.http4s.Status
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.CIString
import smithy4s.Endpoint
import smithy4s.Service
import smithy4s.codecs.PayloadError
import smithy4s.http.HttpContractError
import smithy4s.http.HttpEndpoint
import smithy4s.http.HttpMethod
import smithy4s.http.Metadata
import smithy4s.http.PathParams
import smithy4s.http4s.ServerEndpointMiddleware
import smithy4s.kinds.PolyFunction5
import smithy4s.server.UnaryServerCodecs

/** Interprets a service annotated with `org.polyvariant.ndjson#ndjsonRestJson` as http4s routes.
  *
  * The counterpart to smithy4s's `SimpleRestJsonBuilder`, differing in exactly one respect: it
  * accepts a kind-5 algebra ([[WithStreamedIO]]) instead of a kind-1 `FunctorAlgebra`, so
  * `@streaming` members survive into the method signatures and can be wired to the request and
  * response bodies. Operations without any `@streaming` member are routed the same way
  * `simpleRestJson` would route them, so a service may freely mix both.
  *
  * ==What is delegated==
  *
  * Everything that isn't streaming comes from smithy4s itself, via [[NdjsonRestJsonCodecs]]:
  * decoding inputs, encoding outputs, and encoding declared errors all run the same codec stack
  * `SimpleRestJsonBuilder` runs. Only routing and the two streaming edges are implemented here,
  * because those are the parts smithy4s's own router cannot express — it takes a kind-1 algebra,
  * which has already erased `SI` and `SO` by the time it sees the service.
  *
  * ==Scope==
  *
  * A streaming response body is drained by the server after the handler that produced it has
  * returned. Middleware built on request-scoped state — an `IOLocal` holding the caller's identity,
  * a tracing span — has therefore already gone out of scope by the time the stream runs, even
  * though it was in scope when the operation started.
  *
  * So: resolve anything request-scoped in the `F[...]` that produces the stream, never from inside
  * the stream itself. That effect runs while the request scope is still live; the stream does not.
  * Reading a local lazily from within the stream does not fail — it silently observes whatever the
  * local was reset to — which is why this is stated here rather than left to be discovered.
  * `MiddlewareScopeTests` holds this property.
  *
  * This is inherent to streaming a response rather than an artifact of this builder: nothing an
  * interpreter or a middleware can do keeps a request scope open across a body that is pulled after
  * the response has been returned.
  */
object NdjsonRestJsonBuilder {

  /** Builds routes for `impl`, with `middleware` applied per endpoint.
    *
    * `middleware` is the extension point for whatever a caller needs to wrap around an operation —
    * tracing, metrics, authorization, rate limiting — reading whatever it needs from the endpoint's
    * own hints. The protocol itself knows about none of them.
    *
    * It is a `ServerEndpointMiddleware[F]` — the same type `SimpleRestJsonBuilder` takes — so
    * middleware written for one builder works unchanged with the other. As there, it wraps the
    * handler of an endpoint that has ''already matched'', never the routing decision itself: a
    * request for an unknown path falls through untouched, so these routes compose with others.
    */
  def routes[Alg[_[_, _, _, _, _]], F[_]: Concurrent](
    impl: Alg[WithStreamedIO[F]],
    middleware: ServerEndpointMiddleware[F] = Endpoint.Middleware.noop[HttpApp[F]],
  )(
    using service: Service[Alg]
  ): HttpRoutes[F] = routes(impl, middleware, PartialFunction.empty)

  /** Builds routes for `impl`, with `middleware` applied per endpoint, and a failure mapped by
    * `mapErrors` before it is encoded — what `SimpleRestJsonBuilder.mapErrors` does.
    *
    * Errors are encoded inside the endpoint (see `encodeErrors`), so `middleware` only ever sees
    * the response a declared error, or a request that fails to decode, was answered with. Answering
    * either differently — say, a request that fails to decode with an error of the contract's own —
    * therefore has to happen before that, here. A failure is mapped if `mapErrors` matches it, and
    * then handled exactly as if it had been raised as mapped: encoded if the operation declares it,
    * a 400 if it is an `HttpContractError`, and propagated to `middleware` otherwise.
    *
    * A separate overload rather than a third default parameter, so that the one above keeps its
    * signature.
    */
  def routes[Alg[_[_, _, _, _, _]], F[_]: Concurrent](
    impl: Alg[WithStreamedIO[F]],
    middleware: ServerEndpointMiddleware[F],
    mapErrors: PartialFunction[Throwable, Throwable],
  )(
    using service: Service[Alg]
  ): HttpRoutes[F] = {
    val interpreter: PolyFunction5[service.Operation, WithStreamedIO[F]] =
      service.toPolyFunction(impl)

    val codecs = NdjsonRestJsonCodecs.make[F]

    // Pairing each endpoint with its HttpEndpoint inside a single helper keeps `I` bound: splitting
    // the cast from the use would let the existential escape and the two `I`s stop matching.
    def compile(
      endpoint: service.Endpoint[?, ?, ?, ?, ?]
    ): Option[(HttpEndpoint[?], HttpRoutes[F])] =
      HttpEndpoint
        .cast(endpoint.schema)
        .toOption
        .map { http =>
          val wrap = middleware.prepare(service)(endpoint)
          (http, one(endpoint, http, interpreter, codecs, mapErrors, wrap))
        }

    // `moreSpecific` puts static segments ahead of greedy labels, so an endpoint that could only
    // match by wildcard never shadows an exact one regardless of declaration order.
    service
      .endpoints
      .toList
      .flatMap(compile)
      .sortWith((left, right) => HttpEndpoint.moreSpecific(left._1, right._1))
      .map(_._2)
      .foldLeft(HttpRoutes.empty[F])(_ <+> _)
  }

  /** Routes a single endpoint: match method and path, decode, run, encode.
    *
    * `wrap` is applied to the handler only once the request has matched, so it sees an `HttpApp` —
    * a request that reaches it is one this endpoint has claimed.
    */
  private def one[Alg[_[_, _, _, _, _]], Op[_, _, _, _, _], F[_]: Concurrent, I, E, O, SI, SO](
    endpoint: Endpoint[Op, I, E, O, SI, SO],
    http: HttpEndpoint[I],
    interpreter: PolyFunction5[Op, WithStreamedIO[F]],
    codecs: UnaryServerCodecs.Make[F, (Request[F], PathParams), Response[F]],
    mapErrors: PartialFunction[Throwable, Throwable],
    wrap: HttpApp[F] => HttpApp[F],
  ): HttpRoutes[F] = {
    val run: I => WithStreamedIO[F][I, E, O, SI, SO] =
      input => interpreter(endpoint.wrap(input))

    val operationCodecs = codecs(endpoint.schema)

    val decode = decodeInput(endpoint, operationCodecs)
    val encode = encodeOutput(endpoint, http, operationCodecs)

    def handler(pathParams: PathParams): HttpApp[F] =
      wrap(
        Kleisli { (request: Request[F]) =>
          val respond =
            for {
              input <- decode(request, pathParams)
              result <- run(input)(streamedBody(endpoint, request))
              response <- encode(result._1, result._2)
            } yield response

          encodeErrors(endpoint, operationCodecs, mapErrors, respond)
        }
      )

    Kleisli { (request: Request[F]) =>
      OptionT
        .fromOption[F](matchRequest(http, request))
        .semiflatMap(pathParams => handler(pathParams).run(request))
    }
  }

  /** Encodes an operation's declared errors (`errors: [...]`), and requests that fail to decode, as
    * HTTP responses.
    *
    * The encoding itself is smithy4s's. A declared error gets the status from its `@httpError`, its
    * body and any `@httpHeader` bindings from its own schema, plus the error-type discriminator
    * header — the codecs' `errorEncoder`. A request that fails to decode gets the 400 that
    * `SimpleRestJsonBuilder` answers it with — the codecs' `throwableEncoder`, which encodes
    * `HttpContractError` alone. That is part of behaving like `simpleRestJson` for everything that
    * does not stream, and it applies whether or not the operation declares any errors.
    *
    * Anything else propagates untouched — `throwableEncoder` re-raises it — so the surrounding
    * middleware still sees it and can turn it into a 500 itself. Swallowing it into a canned 500
    * here would hide server faults from exactly the layer that exists to observe them.
    *
    * All of that applies to the failure as `mapErrors` maps it, when it matches: the caller's one
    * chance to answer a failure differently, as the encoded response is all middleware gets to see.
    *
    * This can only help a ''non-streaming'' failure. Once an operation has begun streaming, the
    * status is already committed and there is nowhere left to put an error; such failures have to
    * travel as a member of the output union instead (`failed`, by convention).
    */
  private def encodeErrors[Op[_, _, _, _, _], F[_]: Concurrent, I, E, O, SI, SO](
    endpoint: Endpoint[Op, I, E, O, SI, SO],
    codecs: UnaryServerCodecs[F, (Request[F], PathParams), Response[F], I, E, O],
    mapErrors: PartialFunction[Throwable, Throwable],
    response: F[Response[F]],
  ): F[Response[F]] =
    response.recoverWith { raised =>
      val throwable = mapErrors.applyOrElse(raised, identity)

      endpoint
        .error
        .flatMap(_.liftError(throwable))
        .fold(codecs.throwableEncoder(throwable))(codecs.errorEncoder)
    }

  private def matchRequest[F[_], I](
    http: HttpEndpoint[I],
    request: Request[F],
  ): Option[Map[String, String]] =
    Option
      .when(methodMatches(http.method, request))(())
      .flatMap(_ => http.matches(request.uri.path.segments.map(_.decoded()).toIndexedSeq))

  private def methodMatches[F[_]](method: HttpMethod, request: Request[F]): Boolean =
    method.showCapitalised.equalsIgnoreCase(request.method.name)

  /** The request body, as the operation's streamed-input element type; empty when it has none.
    *
    * The framing follows the streamed member's shape: a `@streaming blob` is the body verbatim,
    * wrapped element-wise into the newtype codegen gave it, while a `@streaming union` is read as
    * newline-delimited JSON and decoded one value per line, or one value per event when it is
    * marked `@serverSentEvents`. Both directions agree on this rule, so an operation reads its
    * input exactly the way a peer would write it as output.
    *
    * A line or event that fails to decode is raised as an `HttpContractError` — the error a
    * malformed unary body raises — so an operation that reads its input before it starts responding
    * answers it with the same 400 (see `encodeErrors`). If the read occurs later, while the
    * response is being streamed, it will fail the stream.
    *
    * `SI` is `Nothing` when the operation streams nothing in, making the empty stream the only
    * inhabitant that could be passed.
    */
  private def streamedBody[Op[_, _, _, _, _], F[_]: Concurrent, I, E, O, SI, SO](
    endpoint: Endpoint[Op, I, E, O, SI, SO],
    request: Request[F],
  ): Stream[F, SI] =
    endpoint
      .streamedInput
      .fold(Stream.empty.covaryAll[F, SI]) { streamed =>
        val decoded =
          StreamFraming.fromSchema(streamed.schema) match {
            case StreamFraming.Raw(wrap, _, _) => request.body.map(wrap)
            case StreamFraming.Ndjson()        =>
              Ndjson.decode(request.body, NdjsonRestJsonCodecs.decoders.fromSchema(streamed.schema))
            case StreamFraming.Sse(terminator) =>
              Sse.decode(
                request.body,
                NdjsonRestJsonCodecs.decoders.fromSchema(streamed.schema),
                terminator,
              )
          }

        decoded.handleErrorWith {
          case error: PayloadError =>
            Stream.raiseError[F](HttpContractError.fromPayloadError(error))
          case error => Stream.raiseError[F](error)
        }
      }

  /** Decodes the operation's input.
    *
    * Ordinarily this is smithy4s's own decoder, which reads metadata and body together exactly as
    * `simpleRestJson` does. An operation that streams its body in cannot use it: that decoder
    * consumes the request body to decode the payload, and those are the very bytes the impl is
    * about to be handed. Such operations decode from metadata alone; the streamed payload member
    * has no metadata binding, so it is simply absent from what the metadata decoder reads.
    */
  private def decodeInput[Op[_, _, _, _, _], F[_]: Concurrent, I, E, O, SI, SO](
    endpoint: Endpoint[Op, I, E, O, SI, SO],
    codecs: UnaryServerCodecs[F, (Request[F], PathParams), Response[F], I, E, O],
  ): (Request[F], PathParams) => F[I] =
    if (endpoint.streamedInput.isEmpty)
      (request, pathParams) => codecs.inputDecoder((request, pathParams))
    else {
      val decoder = Metadata.Decoder.fromSchema(endpoint.schema.input)

      (request, pathParams) => Metadata.decode(metadataOf(request, pathParams))(decoder).liftTo[F]
    }

  /** The request's metadata, with the path parameters this endpoint matched.
    *
    * Only needed on the streamed-input path — everywhere else smithy4s's own decoder builds this
    * itself, from the same pieces.
    */
  private def metadataOf[F[_]](request: Request[F], pathParams: PathParams): Metadata =
    Metadata(
      path = pathParams,
      // smithy4s models a valueless query param (`?flag`) as a None, which http4s's
      // `multiParams` has already flattened away; re-wrap so the shapes line up.
      query = request.uri.query.multiParams.map((k, vs) => (k, vs.map(Some(_)))),
      headers = NdjsonRestJsonCodecs.headersOf(request),
    )

  /** Encodes the response: a framed stream when the operation streams its output, plain JSON
    * otherwise.
    *
    * The non-streaming case is smithy4s's own encoder, so `@httpResponseCode` and `@httpHeader`
    * bindings on the output are honoured. The streaming case cannot use it — that encoder wants a
    * whole body up front — so the envelope's metadata is encoded separately and the body is framed
    * per the streamed member's shape: raw bytes for a `@streaming blob` (labelled with the output's
    * `Content-Type` member if it is set, else with its `@mediaType` if it has one), NDJSON for a
    * `@streaming` union, or server-sent events for one marked `@serverSentEvents`. The status is
    * fixed by `@http(code:)` and committed before the first element is pulled, which is what lets a
    * client render progress, and why a later failure has to travel as an element rather than a
    * status.
    */
  private def encodeOutput[Op[_, _, _, _, _], F[_]: Concurrent, I, E, O, SI, SO](
    endpoint: Endpoint[Op, I, E, O, SI, SO],
    http: HttpEndpoint[I],
    codecs: UnaryServerCodecs[F, (Request[F], PathParams), Response[F], I, E, O],
  ): (O, Stream[F, SO]) => F[Response[F]] =
    endpoint
      .streamedOutput
      .fold[(O, Stream[F, SO]) => F[Response[F]]]((output, _) => codecs.outputEncoder(output)) {
        streamed =>
          val status = Status.fromInt(http.code).getOrElse(Status.Ok)
          val metadataEncoder = Metadata.Encoder.fromSchema(endpoint.schema.output)
          val framing = StreamFraming.fromSchema(streamed.schema)

          val encodeBody: Stream[F, SO] => Stream[F, Byte] =
            framing match {
              case StreamFraming.Raw(_, unwrap, _) => _.map(unwrap)
              case StreamFraming.Ndjson()          =>
                val elementEncoder = NdjsonRestJsonCodecs.encoders.fromSchema(streamed.schema)
                Ndjson.encode(_, elementEncoder)
              case StreamFraming.Sse(terminator) =>
                val elementEncoder = NdjsonRestJsonCodecs.encoders.fromSchema(streamed.schema)
                Sse.encode(_, elementEncoder, terminator)
            }

          (output, stream) => {
            val metadata = metadataEncoder.encode(output)

            Response[F](
              status = metadata.statusCode.flatMap(Status.fromInt(_).toOption).getOrElse(status),
              headers = streamedHeaders(metadata, framing),
              body = encodeBody(stream),
            ).pure[F]
          }
      }

  /** The response headers for a streamed output: whatever the envelope's `@httpHeader` members
    * bind, plus the content type.
    *
    * A `@streaming blob` is bytes this protocol knows nothing about, so an
    * `@httpHeader("Content-Type")` member that is set labels them, as it does under smithy4s's own
    * encoders (and as restJson1's `RestJsonTestPayloadBlob` expects); the blob's `@mediaType`, else
    * `application/octet-stream`, is the label otherwise. NDJSON and server-sent events are this
    * protocol's own framings, so their media type is `put` last and wins over anything the envelope
    * binds.
    */
  private def streamedHeaders(metadata: Metadata, framing: StreamFraming[?]): Headers = {
    val bound = Headers(
      metadata
        .headers
        .toList
        .flatMap((name, values) => values.map(value => Header.Raw(CIString(name.toString), value)))
    )

    framing match {
      case _: StreamFraming.Raw[?] if bound.get(Header[`Content-Type`].name).isDefined => bound
      case _ => bound.put(`Content-Type`(framing.mediaType))
    }
  }

}
