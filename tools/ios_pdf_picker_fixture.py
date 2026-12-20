"""Shared PDF input for the real iOS Files picker journey."""
import hashlib
from pathlib import Path
import plistlib
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
EXPECTED_SHA256 = '8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee'
SOURCE = ROOT / 'android-app/src/androidTest/assets/pdf/crop-rotations.pdf'


def file_provider_stores(device_root):
    group_root = device_root / 'data/Containers/Shared/AppGroup'
    stores = []
    for metadata in group_root.glob('*/.com.apple.mobile_container_manager.metadata.plist'):
        with metadata.open('rb') as stream:
            identifier = plistlib.load(stream).get('MCMMetadataIdentifier')
        if identifier == 'group.com.apple.FileProvider.LocalStorage':
            store = metadata.parent / 'File Provider Storage'
            if store.is_dir():
                stores.append(store)
    return stores


def publish_pdf_picker_fixture(stores):
    if len(stores) != 1 or not stores[0].is_dir():
        raise RuntimeError(f'Expected one local Files provider store, found {stores}')
    if hashlib.sha256(SOURCE.read_bytes()).hexdigest() != EXPECTED_SHA256:
        raise RuntimeError('PDF picker fixture does not match the four-page acceptance digest')
    store = stores[0]
    target_directory = store / 'NoteCore-UI-Backup'
    if store.is_symlink() or target_directory.is_symlink():
        raise RuntimeError('Refusing redirected picker fixture directory')
    target_directory.mkdir(parents=True, exist_ok=True)
    target = target_directory / 'notecore-pdf-picker.pdf'
    if target.is_symlink():
        raise RuntimeError('Refusing redirected picker fixture')
    if target.exists():
        digest = hashlib.sha256(target.read_bytes()).hexdigest()
        if digest != EXPECTED_SHA256:
            raise RuntimeError(f'Refusing to replace unrelated existing picker fixture: {target} ({digest})')
    else:
        with target.open('xb') as stream:
            stream.write(SOURCE.read_bytes())
    if hashlib.sha256(target.read_bytes()).hexdigest() != EXPECTED_SHA256:
        raise RuntimeError('Failed to publish the PDF picker fixture')
    return target


def prepare_ios_pdf_picker_fixture(device, initialize_timeout=20):
    """Publish only to an initialized local provider, never overwriting unrelated files."""
    device_root = Path.home() / 'Library/Developer/CoreSimulator/Devices' / device
    stores = file_provider_stores(device_root)
    if not stores and device_root.is_dir():
        # A fresh simulator can have the provider plist before its storage directory.
        # Launch Files once, then wait briefly for initialization instead of creating
        # a directory that the provider may not monitor.
        subprocess.run(['xcrun', 'simctl', 'launch', device, 'com.apple.DocumentsApp'],
                       cwd=ROOT, capture_output=True, text=True, timeout=30, check=False)
        deadline = time.monotonic() + initialize_timeout
        while not stores and time.monotonic() < deadline:
            time.sleep(0.5)
            stores = file_provider_stores(device_root)
    target = publish_pdf_picker_fixture(stores)
    print(f'[*] iOS Files fixture ready: {target}', flush=True)
    return EXPECTED_SHA256
