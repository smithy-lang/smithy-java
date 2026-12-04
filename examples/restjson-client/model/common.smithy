$version: "2"

namespace smithy.example

@streaming
blob Stream

@sensitive
timestamp Birthday

list ListOfString {
    @length(min: 1)
    member: String
}
