"""Shared PDF input for the real iOS Files picker journey."""
import hashlib
from pathlib import Path
import plistlib

ROOT = Path(__file__).resolve().parents[1]


def ios_pdf_picker_backup_directory(device):
    """Return the isolated local Files directory used by the PDF journey."""
    group_root = (Path.home() / 'Library/Developer/CoreSimulator/Devices' / device /
                  'data/Containers/Shared/AppGroup')
    stores = []
    for metadata in group_root.glob('*/.com.apple.mobile_container_manager.metadata.plist'):
        with metadata.open('rb') as stream:
            identifier = plistlib.load(stream).get('MCMMetadataIdentifier')
        if identifier == 'group.com.apple.FileProvider.LocalStorage':
            stores.append(metadata.parent / 'File Provider Storage')
    if len(stores) != 1:
        raise RuntimeError(f'Expected one local Files provider store, found {stores}')
    return stores[0] / 'NoteCore-UI-Backup'


def prepare_ios_pdf_picker_fixture(device):
    """Place the fixed PDF in the simulator's local Files provider, without touching unrelated files."""
    expected = '8c29b75c713114288652cbd9afe54a65fc82865543e8d5fd81d3bf8a737aa9ee'
    source = ROOT / 'android-app/src/androidTest/assets/pdf/crop-rotations.pdf'
    if hashlib.sha256(source.read_bytes()).hexdigest() != expected:
        raise RuntimeError('PDF picker fixture does not match the four-page acceptance digest')
    target_directory = ios_pdf_picker_backup_directory(device)
    if target_directory.parent.is_symlink() or target_directory.is_symlink():
        raise RuntimeError('Refusing redirected picker fixture directory')
    target_directory.mkdir(parents=True, exist_ok=True)
    target = target_directory / 'notecore-pdf-picker.pdf'
    if target.is_symlink():
        raise RuntimeError('Refusing redirected picker fixture')
    if target.exists():
        digest = hashlib.sha256(target.read_bytes()).hexdigest()
        if digest != expected:
            raise RuntimeError(f'Refusing to replace unrelated existing picker fixture: {target} ({digest})')
    else:
        with target.open('xb') as stream:
            stream.write(source.read_bytes())
    if hashlib.sha256(target.read_bytes()).hexdigest() != expected:
        raise RuntimeError('Failed to publish the PDF picker fixture')
    print(f'[*] iOS Files fixture ready: {target}', flush=True)
    return expected
