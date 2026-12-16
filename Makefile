.PHONY: emu-sound

emu-sound: ## a clean test emulator with sound, Pilot set up (STOP=1 shuts it down)
	@STOP=$(STOP) infra/bin/emu-sound
