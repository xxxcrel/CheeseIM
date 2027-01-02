module github.com/cheeseim/cheesebot

go 1.26.0

require github.com/cheeseim/cheeseim-go-sdk v0.0.0

replace github.com/cheeseim/cheeseim-go-sdk => ../../sdks/go

require google.golang.org/protobuf v1.36.6 // indirect
