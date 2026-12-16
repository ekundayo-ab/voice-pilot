.PHONY: emu-key emu-sound

emu-key: ## type the Claude test key into Pilot on the running test emulator

emu-sound: ## a clean test emulator with sound, Pilot installed (STOP=1 shuts it down)
	@STOP=$(STOP) infra/bin/emu-sound
