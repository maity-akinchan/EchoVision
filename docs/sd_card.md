# EchoVision SD card for Raspberry Pi Zero 2 W

The builder downloads the [DietPi RPi234 ARMv8 Bookworm image](https://dietpi.com/downloads/images/DietPi_RPi234-ARMv8-Bookworm.img.xz), verifies its published SHA-256, and edits the FAT partition without mounting it. It embeds the checked-out Git branch and history. Use a clean clone from a trusted source. No GitHub login is needed on first boot. Internet access is required for DietPi updates and packages.

## 1. Build on a Linux computer

Use Python 3.10 or newer, Git, Bash, mtools, CA certificates and at least 3 GB free. On Ubuntu or Debian, run these commands in a new directory.

```bash
sudo apt-get install python3 git mtools ca-certificates
git clone --branch fix/edge-reliability --single-branch https://github.com/maity-akinchan/EchoVision.git
cd EchoVision
python3 main/scripts/make_sd.py build --country IN
```

Replace `IN` with the two-letter Wi-Fi country code for the deployment. Enter a 2.4 GHz WPA2 network name and passphrase, then a separate 12–96 character password for DietPi's root and dietpi accounts. Use letters, digits or `._@+-`. The resulting `EchoVision.img` contains a login password and a usable Wi-Fi key. Keep it private. Do not upload it to GitHub or share it.

To include the default detector, add `--model /path/to/yolo11n_float16.tflite` to the build command. Supply an actual YOLO11n Float16 TFLite export with matching COCO classes. The builder checks the TFLite header only. Without weights the service can start but object detection needs the file at `/home/dietpi/EchoVision/main/models/yolo11n_float16.tflite`. Restart the engines after installing it.

For a local archive, add `--base /path/to/DietPi_RPi234-ARMv8-Bookworm.img.xz --sha256 HEX_DIGEST` using the official checksum. The builder refuses to overwrite an existing image.

## 2. Write a blank card

Use Raspberry Pi Imager → **Use custom** → `EchoVision.img`. Skip OS customization so DietPi keeps its first-boot configuration. Alternatively, on Linux with a removable USB reader, identify the whole card with `lsblk -o NAME,SIZE,MODEL,RM,MOUNTPOINTS` and unmount its partitions.

**Writing erases the entire selected card.** Back it up and replace `/dev/sdX` below with the actual whole device. The writer requires a removable, unmounted disk and exact confirmation. It requests exclusive access and verifies the written bytes.

```bash
sudo python3 main/scripts/make_sd.py flash EchoVision.img /dev/sdX
```

## 3. Wire and boot

Power down before connecting hardware. The defaults are BCM GPIO 18 (header pin 12) and GPIO 19 (pin 35), with common ground such as pin 6. Use a suitable PWM low-pass filter and amplifier input. Never drive a speaker or headphones directly from GPIO. Do not join the two outputs together. Mono speech is duplicated on both channels. For an alternate board wired to GPIO 12/13, build with `--pins 12_13`.

DietPi enables onboard analog audio. The firmware uses `dtparam=audio=on`, `dtoverlay=audremap,pins_18_19` and camera auto-detection. ALSA selects the Headphones device by name. Avoid enabling other PWM, I²S or PCM overlays on these pins.

Insert the card and power on. Leave power connected through DietPi's setup and reboots. Look for hostname `echovision` in the router's DHCP leases. The setup hook enables Bluetooth, installs dependencies and enables the EchoVision service. Camera inference waits for the Android start command. The setup service retries failed installs after two minutes, with up to four starts per hour.

## 4. Verify and recover

SSH as `dietpi` at the Pi's IP address. Start with the amplifier volume low. The test sets the analog mixer to 35%.

```bash
systemctl is-active echovision
test -f /var/lib/echovision-setup/complete && echo "Setup completed"
echovision-audio-check
bash ~/EchoVision/main/scripts/check_pi.sh
```

If setup failed, log in as root, inspect the journal and retry after correcting power, network or package issues.

```bash
journalctl -u echovision-setup -u echovision -b --no-pager -n 120
systemctl reset-failed echovision-setup
systemctl start echovision-setup
```

If the setup unit is missing, check `/var/lib/dietpi/logs/dietpi-firstrun-setup.log`. DietPi must finish its own first run before the hook can install EchoVision. See [Zero 2 W recovery](edge_system.md#zero-2-w-recovery) for memory and service diagnostics.
