.PHONY: build test android
build:
	go build -o lhcar ./cmd/lhcar
test:
	go test ./...
android:
	gomobile bind -target=android -androidapi=23 -o lhcar.aar ./mobile
