# T3a progress (slot-android koko settings/UI/JNI), branch koko-ui
Status: ALL ITEMS DONE and committed. Full lib run: 623 passed, 0 failed, 2 ignored.
Command: RUSTFLAGS="-L /tmp/egllib" CARGO_TARGET_DIR=/tmp/slotandroid-target-ui cargo +stable test --locked --offline -p slot-android --features runtime-tests --lib
(/tmp/egllib holds libEGL.so / libGLESv2.so symlinks to fix -lEGL link.)
Not verified: pause Screen page L1/R1 arm (needs a live GameSession); on-device behaviour.
