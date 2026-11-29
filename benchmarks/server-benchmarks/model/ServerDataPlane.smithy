$version: "2"

namespace com.amazonaws.sdk.benchmark

use aws.api#service
use aws.auth#sigv4
use aws.protocols#awsJson1_0
use aws.protocols#awsQuery
use aws.protocols#restJson1
use smithy.protocols#rpcv2Cbor

/// One service that carries several benchmark protocols, for server benchmarks: one server, one handler
/// table, the protocol chosen per request. It binds the same operations as the five single-protocol
/// services, whose protocol tests keep their ids. Client and serde benchmarks do not read this file.
///
/// restXml is not carried: its S3-style requests have no XML body and are byte-identical to the restJson1
/// requests for the same operations, so a server cannot tell the two protocols apart on one service.
///
/// The XML namespace ends in the service version, as AWS services' namespaces do; some awsQuery servers
/// derive the query Version from it.
@title("Server Benchmark Data Plane")
@sigv4(name: "serverdataplane")
@rpcv2Cbor
@restJson1
@awsJson1_0
@awsQuery
@xmlNamespace(uri: "https://serverdataplane.amazonaws.com/doc/1999-12-31/")
@service(sdkId: "ServerDataPlane")
service ServerDataPlane {
    version: "1999-12-31"
    operations: [
        Healthcheck
        WideTypes
    ]
    resources: [
        DynamoDBItem
        S3Object
        CloudWatchMetric
    ]
}
