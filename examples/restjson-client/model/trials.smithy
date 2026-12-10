$version: "2"

namespace trials

structure Trials {
    allFieldsOptional: AllFieldsOptional
    attributeUpdates: AttributeUpdates
    codegenStruct: CodegenStruct
    sendMessageRequest: SendMessageRequest
}

// ------- AllFieldsOptional ------- //
structure AllFieldsOptional {
    string1: String
    string2: String
    string3: String
    string4: String
    string5: String
    string6: String
}

// ------- Attribute Updates ------- //
structure AttributeUpdates {
    @required
    requestId: String

    @required
    attributes: AttributeMetadataSet

    @required
    timestamp: String

    // TODO: move this and related tests to an actual timestamp
    metadata: {String: String}
}

@sparse
map AttributeMetadataSet {
    key: String
    value: AttributeMetadataValue
}

structure AttributeMetadataValue {
    @required
    value: UpdateAttributeValue

    @required
    edgeSubscriptionId: String

    @required
    timestamp: String

    // TODO: move this and related tests to an actual timestamp
    metadata: {String: String}
}

union UpdateAttributeValue {
    stringValue: String
    longValue: Long
    doubleValue: Double
    booleanValue: Boolean
    longList: [Long]
    stringList: [String]
    doubleList: [Double]
    booleanList: [Boolean]
    complexAttributeValue: String
}

// ------------------- Struct test ---------------------------------------
structure CodegenStruct {
    @required
    string: String

    @required
    stringMap: {String: String}

    structList: [CodegenStruct]

    @required
    requiredStruct: CodegenOptionalStruct

    // unsigned int
    @required
    @range(min: 0)
    i: PrimitiveInteger = 0

    // unsigned long
    @required
    @range(min: 0)
    l: PrimitiveLong = 0

    // signed int to show difference in formats that can
    // serialize signed and unsigned integer types differently
    @required
    signedI: PrimitiveInteger = 0

    @required
    d: PrimitiveDouble = 0

    @required
    f: PrimitiveFloat = 0

    optionalInt: Integer

    optionalLong: Long

    optionalStructList: [CodegenOptionalStruct]

    optionalStruct: CodegenStruct

    @required
    bool1: PrimitiveBoolean = false

    intList: [Integer]

    blob: Blob

    stringList: [String]

    floatList: [Float]

    doubleList: [Double]

    intMap: {String: Integer}

    optionalStructMap: {String: CodegenOptionalStruct}

    time: Timestamp

    unionMap: {String: UnionStruct}

    enumList: [StringEnum]

    intEnumField: IntegerEnum

    intEnumList: [IntegerEnum]

    intEnumMap: {String: IntegerEnum}

    enumMap: {String: StringEnum}

    sparseStringList: SparseStringList

    sparseStructMap: SparseStructMap

    sparseStructList: SparseStructList
}

@sparse
map SparseStructMap {
    key: String
    value: CodegenOptionalStruct
}

intEnum IntegerEnum {
    ZERO = 0
    ONE = 1
    TWO = 2
}

enum StringEnum {
    ONE
    TWO
    THREE
    FOUR
    FIVE
}

union UnionStruct {
    string: String
    integer: Integer
}

structure CodegenOptionalStruct {
    @required
    string: String

    @required
    timestamp: Double
}

@sparse
list SparseStructList {
    member: CodegenOptionalStruct
}

list ByteList {
    member: Byte
}

list ShortList {
    member: Short
}

@sparse
list SparseStringList {
    member: String
}

// ------------- SendMessageRequest ----------------
structure SendMessageRequest {
    queueId: String
    clusterHostId: String
    messageId: String
    messageBody: Blob
    messageMd5: Blob
    messageAttributes: Blob
    messageAttributesMd5: Blob
    customerId: String
    delaySeconds: Integer
    messageSystemAttributes: Blob
    messageSystemAttributesMd5: Blob
    messageMeteringSize: Long
}
