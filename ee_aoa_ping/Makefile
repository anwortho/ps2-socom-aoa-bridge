EE_BIN = aoa_ping.elf
EE_OBJS = main.o
EE_LIBS = -ldebug -lpatches
EE_CFLAGS += -O2 -Wall -Wextra

all: $(EE_BIN)

clean:
	rm -f $(EE_BIN) $(EE_OBJS)

include $(PS2SDK)/samples/Makefile.pref
include $(PS2SDK)/samples/Makefile.eeglobal
