"""Forward the original installation command to the native Rust installer."""
import os
from pathlib import Path

if __name__ == "__main__":
    os.execl("/bin/bash", "bash", str(Path(__file__).with_suffix(".sh")))
