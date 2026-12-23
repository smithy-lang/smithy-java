# e2e-main-20261223

The benchmark used smithy-java 1.9.1 from branch `main` at commit `3c4e479c0`.
The measurements ran on 2026-12-23 (20:52 to 22:14 UTC).
This run uses the same harness, hosts, modes and case set as the [e2e-main-20261013](../e2e-main-20261013/README.md) run and the [e2e-baseline-20260211](../e2e-baseline-20260211/README.md) run.

## Environment

| Setting | m7i.metal-24xl | m7g.metal |
|---|---|---|
| CPU | Intel Xeon Platinum 8488C, 96 vCPU | AWS Graviton3, 64 vCPU |
| Memory | 384 GiB | 256 GiB |
| OS | Amazon Linux 2023.12.20261219, kernel 6.18.65 | Amazon Linux 2023.12.20261219, kernel 6.18.65 |
| JVM | Amazon Corretto 25.0.5.1+2-LTS, `-Xbatch` | Amazon Corretto 25.0.5.1+2-LTS, `-Xbatch` |
| CPU frequency | The governor uses `performance`. Turbo is off. | The frequency stays constant. |

## Runtime

| Setting or mode | Description |
|---|---|
| Cases | The benchmark uses 71 canonical cases shared across SDKs. |
| Samples | Each host and mode has 3 samples. Each sample comes from a separate JVM run. |
| stub | The client receives prepared responses within the process. The mode uses no sockets. |
| https | The client uses smithy-java's HTTP client to connect to a loopback test server in a child JVM. The connection uses HTTP/1.1 over TLS 1.3. |

Each host ran one mode. The four host and mode combinations ran at the same time on four hosts.

Each case warms up for at least 100,000 calls and 20 seconds, whichever comes later.
Warmup then continues until JIT compilation stays below 2% of wall time for 5 consecutive chunks of 2,000 calls and at least 1 second.
Warmup gives up at twice the floor.
After warmup, each case runs for at least 1 second of process CPU time.
After this minimum, measurement stops at 50,000 iterations or 5 seconds of process CPU time, whichever comes first.

Response fixtures use the same wire bytes as the serde benchmarks.
The harness decodes CBOR bodies and `@httpPayload` blobs from base64 and removes JSON whitespace outside strings.
XML bodies remain unchanged.

## Results

The results use operations per CPU second (`ops/CPU-sec`).
For each case, the table uses the median of the 3 samples.
Each protocol row shows the geometric mean of these medians for that protocol.
The overall row shows the geometric mean of these medians across all 71 cases.

| Protocol (cases) | m7i stub | m7g stub | m7i https | m7g https |
|---|---:|---:|---:|---:|
| AwsJson1.0 (22) | 148,201 | 168,833 | 42,112 | 42,974 |
| AwsQuery (10) | 79,865 | 94,519 | 30,397 | 31,216 |
| RestJson1 (10) | 155,774 | 176,976 | 31,235 | 32,871 |
| RestXml (10) | 146,550 | 180,230 | 31,022 | 32,407 |
| RpcV2Cbor (19) | 132,780 | 157,425 | 41,265 | 42,663 |
| **Overall (71)** | **132,626** | **155,138** | **36,740** | **37,945** |

## Difference from e2e-main-20261013

Each cell shows the geometric mean of the previous run, the geometric mean of this run, and the change.
The previous run is smithy-java 1.7.0 at commit `304e02511`, measured on 2026-10-13.

| Protocol (cases) | m7i stub | m7g stub | m7i https | m7g https |
|---|---:|---:|---:|---:|
| AwsJson1.0 (22) | 155,449 → 148,201 (-4.7%) | 175,710 → 168,833 (-3.9%) | 36,759 → 42,112 (+14.6%) | 42,192 → 42,974 (+1.9%) |
| AwsQuery (10) | 82,780 → 79,865 (-3.5%) | 96,537 → 94,519 (-2.1%) | 27,127 → 30,397 (+12.1%) | 30,022 → 31,216 (+4.0%) |
| RestJson1 (10) | 156,662 → 155,774 (-0.6%) | 187,639 → 176,976 (-5.7%) | 27,328 → 31,235 (+14.3%) | 31,562 → 32,871 (+4.1%) |
| RestXml (10) | 153,565 → 146,550 (-4.6%) | 172,954 → 180,230 (+4.2%) | 27,150 → 31,022 (+14.3%) | 31,082 → 32,407 (+4.3%) |
| RpcV2Cbor (19) | 131,070 → 132,780 (+1.3%) | 161,049 → 157,425 (-2.3%) | 35,935 → 41,265 (+14.8%) | 40,731 → 42,663 (+4.7%) |
| **Overall (71)** | **135,815 → 132,626 (-2.3%)** | **158,886 → 155,138 (-2.4%)** | **32,171 → 36,740 (+14.2%)** | **36,633 → 37,945 (+3.6%)** |

### Per-case difference

Each cell shows the median of this run in `ops/CPU-sec` and the change from the median of the previous run.

| Case | m7i stub | m7g stub | m7i https | m7g https |
|---|---:|---:|---:|---:|
| `awsJson1_0_GetItemInput_Baseline` | 375,600 (-9.3%) | 427,100 (-8.0%) | 57,500 (+15.0%) | 62,400 (+0.6%) |
| `awsJson1_0_GetItemOutputBinary_L` | 31,847 (+0.6%) | 29,940 (-4.2%) | 22,321 (+12.5%) | 19,920 (-1.2%) |
| `awsJson1_0_GetItemOutputBinary_M` | 143,500 (+11.8%) | 157,700 (-4.3%) | 47,170 (+16.0%) | 45,455 (-1.8%) |
| `awsJson1_0_GetItemOutputBinary_S` | 222,100 (-23.6%) | 240,300 (-8.8%) | 55,700 (+20.3%) | 56,100 (+0.0%) |
| `awsJson1_0_GetItemOutput_Baseline` | 323,200 (-5.6%) | 370,600 (-27.3%) | 60,200 (+18.7%) | 62,700 (-1.9%) |
| `awsJson1_0_GetItemOutput_L` | 45,045 (+17.1%) | 43,478 (-3.5%) | 24,752 (+12.9%) | 23,810 (-0.5%) |
| `awsJson1_0_GetItemOutput_M` | 166,600 (+15.9%) | 150,200 (-9.2%) | 48,544 (+13.6%) | 49,505 (-1.0%) |
| `awsJson1_0_GetItemOutput_S` | 277,800 (-4.8%) | 308,600 (-8.5%) | 55,500 (+15.4%) | 57,800 (-1.4%) |
| `awsJson1_0_HealthcheckRequest_Example` | 367,500 (-9.5%) | 427,100 (-6.8%) | 59,300 (+16.7%) | 63,100 (+3.4%) |
| `awsJson1_0_HealthcheckResponse_Example` | 379,100 (-10.7%) | 377,300 (-7.0%) | 59,200 (+17.0%) | 62,300 (+1.6%) |
| `awsJson1_0_PutItemRequest_Baseline` | 350,900 (-9.7%) | 412,200 (-6.5%) | 59,900 (+21.0%) | 61,300 (-0.5%) |
| `awsJson1_0_PutItemRequest_BinaryData_L` | 11,574 (-0.2%) | 13,774 (+0.6%) | 6,820 (+1.2%) | 7,026 (+2.4%) |
| `awsJson1_0_PutItemRequest_BinaryData_M` | 74,400 (-8.0%) | 94,100 (+0.1%) | 30,864 (+8.6%) | 30,488 (+0.6%) |
| `awsJson1_0_PutItemRequest_BinaryData_S` | 276,600 (-20.0%) | 370,400 (-11.1%) | 58,000 (+16.0%) | 60,500 (+1.7%) |
| `awsJson1_0_PutItemRequest_MixedItem_L` | 55,200 (-3.0%) | 64,000 (+12.9%) | 29,940 (+10.8%) | 29,412 (+7.6%) |
| `awsJson1_0_PutItemRequest_MixedItem_M` | 123,600 (-1.4%) | 149,100 (+8.8%) | 43,478 (+13.9%) | 45,045 (+7.2%) |
| `awsJson1_0_PutItemRequest_MixedItem_S` | 279,900 (-3.7%) | 330,300 (+1.1%) | 55,900 (+16.3%) | 58,400 (+5.8%) |
| `awsJson1_0_PutItemRequest_Nested_L` | 201,600 (-2.3%) | 252,500 (+14.5%) | 53,000 (+16.6%) | 54,900 (+6.8%) |
| `awsJson1_0_PutItemRequest_Nested_M` | 314,200 (-5.1%) | 358,900 (-4.0%) | 57,600 (+17.5%) | 61,500 (+5.7%) |
| `awsJson1_0_PutItemRequest_ShallowMap_L` | 52,900 (-4.3%) | 59,900 (+1.0%) | 28,571 (+10.9%) | 28,571 (+2.3%) |
| `awsJson1_0_PutItemRequest_ShallowMap_M` | 121,900 (-7.2%) | 149,200 (-1.2%) | 43,860 (+14.9%) | 45,455 (+2.7%) |
| `awsJson1_0_PutItemRequest_ShallowMap_S` | 245,900 (-9.6%) | 342,600 (-6.3%) | 56,400 (+16.2%) | 59,400 (+1.4%) |
| `awsQuery_GetMetricDataRequest_L` | 54,700 (-1.1%) | 66,900 (+17.4%) | 26,596 (+6.4%) | 25,641 (+7.2%) |
| `awsQuery_GetMetricDataRequest_M` | 85,700 (-4.4%) | 93,400 (-19.7%) | 37,313 (+9.7%) | 37,037 (-3.0%) |
| `awsQuery_GetMetricDataRequest_S` | 211,100 (-5.1%) | 237,800 (-4.8%) | 52,100 (+15.7%) | 54,000 (+3.8%) |
| `awsQuery_GetMetricDataResponse_L` | 7,360 (-1.3%) | 7,920 (-0.5%) | 5,389 (+4.8%) | 5,680 (+1.4%) |
| `awsQuery_GetMetricDataResponse_M` | 51,400 (-0.8%) | 66,200 (-1.0%) | 30,864 (+17.3%) | 31,056 (+6.8%) |
| `awsQuery_GetMetricDataResponse_S` | 136,700 (+0.8%) | 140,900 (-1.5%) | 45,045 (+17.1%) | 45,045 (+1.8%) |
| `awsQuery_PutMetricDataRequest_Baseline` | 365,100 (+4.2%) | 451,900 (-3.9%) | 60,000 (+20.0%) | 64,400 (+3.4%) |
| `awsQuery_PutMetricDataRequest_L` | 19,157 (-1.5%) | 22,124 (+4.9%) | 11,792 (+1.9%) | 12,165 (+4.6%) |
| `awsQuery_PutMetricDataRequest_M` | 115,900 (-6.3%) | 147,200 (+3.3%) | 42,735 (+12.0%) | 45,045 (+9.0%) |
| `awsQuery_PutMetricDataRequest_S` | 254,500 (-18.0%) | 352,300 (-10.7%) | 57,500 (+17.3%) | 61,100 (+5.2%) |
| `restJson1_CopyObjectOutput_Baseline` | 332,100 (-6.5%) | 371,100 (-10.2%) | 59,100 (+18.2%) | 60,500 (+0.8%) |
| `restJson1_CopyObjectOutput_M` | 242,800 (+26.1%) | 228,500 (-0.4%) | 49,020 (+19.6%) | 49,020 (+2.0%) |
| `restJson1_CopyObjectRequest_Baseline` | 338,200 (-8.1%) | 376,000 (-9.9%) | 59,600 (+19.2%) | 61,700 (+3.7%) |
| `restJson1_CopyObjectRequest_M` | 84,200 (-5.1%) | 119,300 (-4.3%) | 37,594 (+11.3%) | 38,462 (+0.8%) |
| `restJson1_GetObject_L` | 131,100 (+1.8%) | 123,400 (-4.5%) | 5,780 (+7.3%) | 6,627 (+14.9%) |
| `restJson1_GetObject_M` | 326,800 (+16.3%) | 310,400 (-7.3%) | 54,100 (+21.2%) | 54,700 (+4.4%) |
| `restJson1_GetObject_S` | 316,400 (-8.5%) | 333,000 (-6.1%) | 53,100 (+16.8%) | 56,300 (+6.8%) |
| `restJson1_PutObject_L` | 4,371 (-0.2%) | 6,028 (-0.3%) | 2,715 (+0.4%) | 3,134 (+4.9%) |
| `restJson1_PutObject_M` | 199,200 (-7.1%) | 292,200 (-6.3%) | 53,000 (+14.5%) | 55,000 (+0.4%) |
| `restJson1_PutObject_S` | 310,400 (-8.5%) | 352,700 (-6.9%) | 57,000 (+16.3%) | 59,500 (+3.7%) |
| `restXml_CopyObjectOutput_Baseline` | 311,500 (-4.3%) | 343,500 (+5.4%) | 58,100 (+16.2%) | 58,900 (+1.9%) |
| `restXml_CopyObjectOutput_M` | 178,100 (-18.3%) | 232,200 (-0.6%) | 47,170 (+17.9%) | 46,296 (+0.9%) |
| `restXml_CopyObjectRequest_Baseline` | 323,900 (-4.5%) | 348,500 (+5.1%) | 55,000 (+13.3%) | 59,900 (+6.0%) |
| `restXml_CopyObjectRequest_M` | 84,500 (-5.6%) | 118,100 (-1.0%) | 37,313 (+10.4%) | 37,879 (+0.0%) |
| `restXml_GetObject_L` | 125,900 (-1.6%) | 130,200 (+3.1%) | 6,060 (+16.5%) | 6,527 (+13.5%) |
| `restXml_GetObject_M` | 255,600 (-5.6%) | 372,800 (+15.4%) | 54,000 (+21.0%) | 54,300 (+4.0%) |
| `restXml_GetObject_S` | 334,300 (-1.7%) | 371,200 (+2.1%) | 55,300 (+18.3%) | 57,100 (+3.8%) |
| `restXml_PutObject_L` | 4,371 (-0.7%) | 6,040 (+0.0%) | 2,720 (+0.9%) | 3,127 (+5.4%) |
| `restXml_PutObject_M` | 213,600 (-12.4%) | 287,500 (-0.8%) | 52,500 (+13.4%) | 55,400 (+3.6%) |
| `restXml_PutObject_S` | 299,600 (+11.9%) | 352,100 (+14.8%) | 56,800 (+15.9%) | 58,900 (+4.1%) |
| `rpcv2Cbor_GetItemOutputBinary_L` | 33,784 (+3.4%) | 38,760 (-1.6%) | 23,697 (+13.7%) | 22,831 (+4.1%) |
| `rpcv2Cbor_GetItemOutputBinary_M` | 117,300 (+0.3%) | 136,500 (-5.8%) | 45,455 (+15.5%) | 46,729 (+7.5%) |
| `rpcv2Cbor_GetItemOutputBinary_S` | 255,400 (-2.6%) | 290,000 (-7.8%) | 53,900 (+17.5%) | 56,600 (+4.7%) |
| `rpcv2Cbor_GetItemOutput_Baseline` | 337,000 (-2.8%) | 388,100 (-6.5%) | 57,800 (+16.8%) | 61,600 (+4.1%) |
| `rpcv2Cbor_GetItemOutput_L` | 34,722 (-2.1%) | 35,971 (-0.7%) | 23,923 (+13.4%) | 23,256 (+4.2%) |
| `rpcv2Cbor_GetItemOutput_M` | 149,800 (+17.4%) | 170,600 (-4.7%) | 46,729 (+15.9%) | 46,729 (+3.7%) |
| `rpcv2Cbor_GetItemOutput_S` | 253,100 (-1.1%) | 243,100 (-7.0%) | 54,600 (+16.8%) | 56,200 (+4.1%) |
| `rpcv2Cbor_PutItemRequest_Baseline` | 334,200 (-1.7%) | 392,100 (-5.6%) | 58,100 (+19.7%) | 61,600 (+6.9%) |
| `rpcv2Cbor_PutItemRequest_BinaryData_L` | 15,974 (+0.3%) | 21,368 (+0.0%) | 9,080 (+2.0%) | 10,101 (+4.6%) |
| `rpcv2Cbor_PutItemRequest_BinaryData_M` | 94,800 (-1.0%) | 129,400 (-0.9%) | 37,313 (+12.7%) | 40,323 (+4.0%) |
| `rpcv2Cbor_PutItemRequest_BinaryData_S` | 259,700 (-3.5%) | 373,900 (-5.6%) | 57,100 (+18.8%) | 59,700 (+3.5%) |
| `rpcv2Cbor_PutItemRequest_MixedItem_L` | 70,800 (+5.4%) | 79,200 (+6.9%) | 34,014 (+12.9%) | 34,483 (+7.6%) |
| `rpcv2Cbor_PutItemRequest_MixedItem_M` | 139,000 (+2.1%) | 170,200 (+2.5%) | 46,296 (+15.7%) | 47,619 (+5.7%) |
| `rpcv2Cbor_PutItemRequest_MixedItem_S` | 270,700 (+2.1%) | 317,100 (-2.2%) | 55,900 (+18.5%) | 57,400 (+5.3%) |
| `rpcv2Cbor_PutItemRequest_Nested_L` | 201,000 (+6.3%) | 246,400 (+0.7%) | 53,100 (+16.8%) | 53,700 (+3.9%) |
| `rpcv2Cbor_PutItemRequest_Nested_M` | 289,300 (-1.2%) | 345,100 (-4.6%) | 55,600 (+14.5%) | 59,500 (+5.9%) |
| `rpcv2Cbor_PutItemRequest_ShallowMap_L` | 67,000 (+2.1%) | 72,000 (+2.4%) | 31,847 (+10.8%) | 32,051 (+3.2%) |
| `rpcv2Cbor_PutItemRequest_ShallowMap_M` | 148,400 (+4.7%) | 172,400 (+2.4%) | 46,296 (+13.9%) | 47,619 (+1.9%) |
| `rpcv2Cbor_PutItemRequest_ShallowMap_S` | 240,400 (-1.6%) | 341,700 (-3.2%) | 56,300 (+17.1%) | 59,800 (+5.5%) |

## Difference from the baseline

Each cell shows the baseline geometric mean, the geometric mean of this run, and the ratio of this run to the baseline.
The baseline is smithy-java 0.0.3 at commit `df20d6edd`, measured on 2026-10-12 with the same harness.

| Protocol (cases) | m7i stub | m7g stub | m7i https | m7g https |
|---|---:|---:|---:|---:|
| AwsJson1.0 (22) | 38,616 → 148,201 (3.84x) | 44,296 → 168,833 (3.81x) | 9,738 → 42,112 (4.32x) | 9,526 → 42,974 (4.51x) |
| AwsQuery (10) | 16,175 → 79,865 (4.94x) | 16,782 → 94,519 (5.63x) | 6,511 → 30,397 (4.67x) | 5,221 → 31,216 (5.98x) |
| RestJson1 (10) | 36,598 → 155,774 (4.26x) | 37,687 → 176,976 (4.70x) | 7,085 → 31,235 (4.41x) | 6,988 → 32,871 (4.70x) |
| RestXml (10) | 36,253 → 146,550 (4.04x) | 36,636 → 180,230 (4.92x) | 6,974 → 31,022 (4.45x) | 6,488 → 32,407 (4.99x) |
| RpcV2Cbor (19) | 41,370 → 132,780 (3.21x) | 44,277 → 157,425 (3.56x) | 9,806 → 41,265 (4.21x) | 9,189 → 42,663 (4.64x) |
| **Overall (71)** | **34,229 → 132,626 (3.87x)** | **36,766 → 155,138 (4.22x)** | **8,409 → 36,740 (4.37x)** | **7,861 → 37,945 (4.83x)** |

## Notes

The two runs of `main` are 10 weeks apart and ran on different host images, so the difference includes the JDK and the kernel as well as the code.
This run used Corretto 25.0.5.1+2-LTS and kernel 6.18.65. The previous run used Corretto 25.0.4.1+10-LTS and kernel 6.18.54.

In `https` mode on m7i.metal-24xl, every case is faster than in the previous run, from +0.4% (`restJson1_PutObject_L`) to +21.2% (`restJson1_GetObject_M`).
The client now spends about 17 µs of CPU per small call, compared with about 20 µs in the previous run.
Since the previous run, the epoll transport lets a thread wait for the response in the kernel before it parks.
A separate comparison of that change alone, with both builds on one host, measured +19.8% for RestJson1 in `https` mode on m7i.metal-24xl.

In `https` mode on m7g.metal, the overall gain is +3.6%.
63 of the 71 cases are faster, and the other 8 are slower by 3.0% or less.

In `stub` mode, the overall result is 2.3% lower on m7i.metal-24xl and 2.4% lower on m7g.metal.
51 of the 71 cases are slower on m7i.metal-24xl and 48 are slower on m7g.metal.
The per-case changes range from -23.6% to +26.1% on m7i.metal-24xl and from -27.3% to +17.4% on m7g.metal.
The 3 samples of one case in this run differ by up to 29% on m7i.metal-24xl and up to 15% on m7g.metal in `stub` mode, so a per-case change in that mode is not reliable.
These runs do not show whether the lower `stub` result comes from the code or from the newer JDK and kernel.

Every case is faster than the baseline on every host and mode.

On m7g.metal in `stub` mode, `restJson1_GetObject_S` is flagged under-warmed in 3 of 3 samples, as in both earlier runs.

In `https` mode, the client's CPU-to-wall ratio is 0.64 on m7i.metal-24xl and 0.78 on m7g.metal.
The blocked time per small call is about 13 µs on m7i.metal-24xl and 6 µs on m7g.metal.
The metric counts only the client process's CPU time, so the blocked time does not affect `ops/CPU-sec`.
