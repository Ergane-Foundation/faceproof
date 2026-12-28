// SPDX-License-Identifier: Apache-2.0
import type { ReactNode } from 'react';
import { Alert } from 'react-native';
import {
  act,
  fireEvent,
  render,
  screen,
  waitFor,
} from '@testing-library/react-native';

// Native-only packages. The camera never mounts in these tests because no
// device is returned, so only the hooks need stubs. The permission object is
// shared so a test can flip hasPermission and get the denied branch.
const mockCameraPermission = {
  hasPermission: true,
  requestPermission: jest.fn(async () => true),
};
jest.mock('react-native-vision-camera', () => ({
  Camera: 'Camera',
  useCameraDevice: () => null,
  useCameraPermission: () => mockCameraPermission,
  useFrameProcessor: () => null,
}));
jest.mock('react-native-vision-camera-face-detector', () => ({
  useFaceDetector: () => ({ detectFaces: () => [] }),
}));
jest.mock('react-native-worklets-core', () => ({
  useRunOnJS: (fn: unknown) => fn,
}));
jest.mock('react-native-blob-util', () => ({ fs: {} }));
jest.mock('@react-native-async-storage/async-storage', () => ({
  getItem: jest.fn(async () => null),
  setItem: jest.fn(async () => undefined),
}));
jest.mock('@react-native-community/netinfo', () => ({
  __esModule: true,
  default: { addEventListener: () => () => {} },
}));

// Keep the real liveness logic; replace only the calls into native code.
jest.mock('faceproof', () => ({
  ...jest.requireActual('faceproof'),
  BiometricSDK: {
    getPendingRecords: jest.fn(async () => []),
    markSynced: jest.fn(async () => true),
    purgeSyncedRecords: jest.fn(async () => true),
    // Always index 0: picks blink, then smile.
    createSecureRandomInt: jest.fn(async () => () => 0),
  },
}));

import { BiometricSDK, type AttendanceRecord } from 'faceproof';
import { ThemeProvider } from '../ThemeContext';
import { FaceCamera } from '../FaceCamera';
import MenuScreen from '../screens/MenuScreen';
import EnrollScreen from '../screens/EnrollScreen';
import VerifyScreen from '../screens/VerifyScreen';
import SyncScreen from '../screens/SyncScreen';

const Wrapper = ({ children }: { children: ReactNode }) => (
  <ThemeProvider>{children}</ThemeProvider>
);

describe('MenuScreen', () => {
  it('navigates to the chosen screen', () => {
    const navigate = jest.fn();
    render(<MenuScreen navigate={navigate} initStatus="ready" />, {
      wrapper: Wrapper,
    });
    fireEvent.press(screen.getByRole('button', { name: /Enroll Worker/ }));
    expect(navigate).toHaveBeenCalledWith('enroll');
  });

  it('shows when initialization failed', () => {
    render(<MenuScreen navigate={jest.fn()} initStatus="failed" />, {
      wrapper: Wrapper,
    });
    expect(screen.getByText(/Init Failed/)).toBeTruthy();
  });

  it('shows the error code and the model setup hint when initialize rejects', () => {
    render(
      <MenuScreen
        navigate={jest.fn()}
        initStatus="failed"
        initError={{
          code: 'MODEL_NOT_FOUND',
          message: 'detector.tflite is missing',
        }}
      />,
      { wrapper: Wrapper }
    );
    expect(screen.getByText('MODEL_NOT_FOUND')).toBeTruthy();
    expect(screen.getByText('Run yarn setup:models and rebuild')).toBeTruthy();
    expect(screen.getByText('detector.tflite is missing')).toBeTruthy();
  });

  it('shows the message without a hint for an unmapped code', () => {
    render(
      <MenuScreen
        navigate={jest.fn()}
        initStatus="failed"
        initError={{ code: 'NATIVE_ERROR', message: 'interpreter closed' }}
      />,
      { wrapper: Wrapper }
    );
    expect(screen.getByText('NATIVE_ERROR')).toBeTruthy();
    expect(screen.getByText('interpreter closed')).toBeTruthy();
    expect(screen.queryByText(/yarn setup:models/)).toBeNull();
  });

  it('shows no error details while initialization has not failed', () => {
    render(
      <MenuScreen
        navigate={jest.fn()}
        initStatus="pending"
        initError={{ code: 'MODEL_NOT_FOUND' }}
      />,
      { wrapper: Wrapper }
    );
    expect(screen.queryByText('MODEL_NOT_FOUND')).toBeNull();
  });

  it('exposes every menu entry as a button', () => {
    render(<MenuScreen navigate={jest.fn()} initStatus="ready" />, {
      wrapper: Wrapper,
    });
    for (const name of [
      /Enroll Worker/,
      /Verify \+ Liveness/,
      /Benchmark/,
      /Sync/,
    ]) {
      expect(screen.getByRole('button', { name })).toBeTruthy();
    }
  });

  it('marks the active theme as selected and switches on press', () => {
    render(<MenuScreen navigate={jest.fn()} initStatus="ready" />, {
      wrapper: Wrapper,
    });
    // The default is "auto", and an emoji alone tells a screen reader nothing.
    expect(
      screen.getByRole('button', { name: 'System theme', selected: true })
    ).toBeTruthy();
    fireEvent.press(screen.getByRole('button', { name: 'Dark theme' }));
    expect(
      screen.getByRole('button', { name: 'Dark theme', selected: true })
    ).toBeTruthy();
    expect(
      screen.getByRole('button', { name: 'System theme', selected: false })
    ).toBeTruthy();
  });
});

describe('EnrollScreen', () => {
  it('disables capture while no ID is entered and no face is in view', async () => {
    render(<EnrollScreen navigate={jest.fn()} isActive />, {
      wrapper: Wrapper,
    });
    const button = await screen.findByRole('button', {
      name: /Capture 3 & Enroll/,
    });
    expect(button.props.accessibilityState?.disabled).toBe(true);
  });

  it('offers Back to menu as a button', async () => {
    const navigate = jest.fn();
    render(<EnrollScreen navigate={navigate} isActive />, {
      wrapper: Wrapper,
    });
    fireEvent.press(
      await screen.findByRole('button', { name: 'Back to menu' })
    );
    expect(navigate).toHaveBeenCalledWith('menu');
  });
});

describe('SyncScreen', () => {
  const mockSDK = BiometricSDK as unknown as {
    getPendingRecords: jest.Mock;
    markSynced: jest.Mock;
    purgeSyncedRecords: jest.Mock;
  };
  const originalFetch = globalThis.fetch;
  let alertSpy: jest.SpyInstance;

  const makeRecords = (count: number): AttendanceRecord[] =>
    Array.from({ length: count }, (_, i) => ({
      id: `record-${i}`,
      workerId: `worker-${i}`,
      timestamp: 1_700_000_000_000 + i,
      confidence: 0.9,
      deviceId: 'device-1',
      signature: 'signature',
    }));

  const okResponse = (results: { id: string; status: string }[]) => ({
    ok: true,
    status: 200,
    json: async () => ({ results }),
  });

  // The server confirms every record it was sent.
  const storedResponse = (_url: string, init: { body: string }) => {
    const { records } = JSON.parse(init.body);
    return Promise.resolve(
      okResponse(
        records.map((r: AttendanceRecord) => ({
          id: r.id,
          status: 'stored',
        }))
      )
    );
  };

  const renderAndSync = async (records: AttendanceRecord[]) => {
    mockSDK.getPendingRecords.mockResolvedValue(records);
    render(<SyncScreen navigate={jest.fn()} />, { wrapper: Wrapper });
    fireEvent.changeText(
      screen.getByPlaceholderText(
        'https://<api-id>.execute-api.<region>.amazonaws.com/sync'
      ),
      'https://example.com/sync'
    );
    fireEvent.changeText(screen.getByPlaceholderText('Access token'), 'token');
    fireEvent.press(
      await screen.findByRole('button', {
        name: `Sync ${records.length} record(s)`,
      })
    );
  };

  beforeEach(() => {
    alertSpy = jest.spyOn(Alert, 'alert').mockImplementation(() => {});
  });

  afterEach(() => {
    alertSpy.mockRestore();
    globalThis.fetch = originalFetch;
    mockSDK.getPendingRecords.mockReset().mockResolvedValue([]);
    mockSDK.markSynced.mockClear();
    mockSDK.purgeSyncedRecords.mockClear();
  });

  it('announces the sync button as disabled until it is configured', async () => {
    render(<SyncScreen navigate={jest.fn()} />, { wrapper: Wrapper });
    // Without an endpoint and a token nothing may be uploaded.
    expect(
      await screen.findByRole('button', {
        name: /Enter endpoint and token to sync/,
        disabled: true,
      })
    ).toBeTruthy();
    expect(
      screen.getByRole('button', { name: 'Refresh', disabled: false })
    ).toBeTruthy();
    expect(
      screen.getByRole('button', { name: 'Back to menu', disabled: false })
    ).toBeTruthy();
  });

  it('uploads more than one batch in requests of at most 100 records', async () => {
    const fetchMock = jest.fn(storedResponse);
    globalThis.fetch = fetchMock as unknown as typeof fetch;
    const records = makeRecords(250);

    await renderAndSync(records);

    await waitFor(() =>
      expect(alertSpy).toHaveBeenCalledWith(
        'Synced',
        '250 of 250 record(s) uploaded and removed from the device.'
      )
    );
    expect(fetchMock).toHaveBeenCalledTimes(3);
    for (const [, init] of fetchMock.mock.calls) {
      expect(JSON.parse(init.body).records.length).toBeLessThanOrEqual(100);
    }
    const marked = mockSDK.markSynced.mock.calls.flatMap(([ids]) => ids);
    expect(marked).toEqual(records.map((r) => r.id));
    expect(mockSDK.purgeSyncedRecords).toHaveBeenCalledTimes(3);
  });

  it('keeps earlier batches synced when a later batch fails', async () => {
    const fetchMock = jest
      .fn()
      .mockImplementationOnce(storedResponse)
      .mockRejectedValueOnce(new Error('Network request failed'));
    globalThis.fetch = fetchMock as unknown as typeof fetch;
    const records = makeRecords(250);

    await renderAndSync(records);

    await waitFor(() =>
      expect(alertSpy).toHaveBeenCalledWith(
        'Sync failed',
        '100 of 250 record(s) uploaded before the failure. Network request failed'
      )
    );
    // Stops at the failed batch: the third batch is never sent, only the
    // first batch is marked synced, and the rest stay pending.
    expect(fetchMock).toHaveBeenCalledTimes(2);
    expect(mockSDK.markSynced).toHaveBeenCalledTimes(1);
    expect(mockSDK.markSynced).toHaveBeenCalledWith(
      records.slice(0, 100).map((r) => r.id)
    );
    // The pending list is reloaded even though the sync failed.
    expect(mockSDK.getPendingRecords.mock.calls.length).toBeGreaterThan(1);
  });

  it('marks only stored and duplicate records when some fail', async () => {
    const records = makeRecords(3);
    globalThis.fetch = jest.fn(async () =>
      okResponse([
        { id: records[0]!.id, status: 'stored' },
        { id: records[1]!.id, status: 'duplicate' },
        { id: records[2]!.id, status: 'failed' },
      ])
    ) as unknown as typeof fetch;

    await renderAndSync(records);

    await waitFor(() =>
      expect(alertSpy).toHaveBeenCalledWith(
        'Synced with errors',
        '2 of 3 record(s) uploaded and removed from the device. 1 will be retried.'
      )
    );
    expect(mockSDK.markSynced).toHaveBeenCalledWith([
      records[0]!.id,
      records[1]!.id,
    ]);
    expect(mockSDK.purgeSyncedRecords).toHaveBeenCalledTimes(1);
  });
});

describe('FaceCamera', () => {
  afterEach(() => {
    mockCameraPermission.hasPermission = true;
    mockCameraPermission.requestPermission = jest.fn(async () => true);
  });

  it('offers a button to ask for the camera when permission is missing', async () => {
    mockCameraPermission.hasPermission = false;
    // The app asks once on mount; a refusal leaves the button on screen.
    mockCameraPermission.requestPermission = jest.fn(async () => false);
    render(<FaceCamera isActive={false} />, { wrapper: Wrapper });
    await act(async () => {});
    expect(
      screen.getByRole('button', { name: /Grant camera access/ })
    ).toBeTruthy();
  });
});

describe('VerifyScreen', () => {
  beforeEach(() => jest.useFakeTimers());
  afterEach(() => jest.useRealTimers());

  it('starts a session with the challenges chosen by the random source', async () => {
    render(
      <VerifyScreen navigate={jest.fn()} isActive onResult={jest.fn()} />,
      {
        wrapper: Wrapper,
      }
    );
    expect(await screen.findByText('Step 1 of 2: Blink twice')).toBeTruthy();
  });

  it('fails the session after the timeout even without camera frames', async () => {
    render(
      <VerifyScreen navigate={jest.fn()} isActive onResult={jest.fn()} />,
      {
        wrapper: Wrapper,
      }
    );
    await screen.findByText(/Step 1 of 2/);
    await act(async () => {
      jest.advanceTimersByTime(13_000);
    });
    expect(screen.getByText('Not verified')).toBeTruthy();
    expect(screen.getByText(/not completed within 12 s/)).toBeTruthy();
  });
});
