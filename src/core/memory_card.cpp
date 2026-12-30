// SPDX-FileCopyrightText: 2019-2024 Connor McLaughlin <stenzek@gmail.com>
// SPDX-FileCopyrightText: 2026 lim2222
// SPDX-License-Identifier: GPL-3.0-only
//
// Modified for ArcadeDuck by lim2222, 2026.
//
// PlayStation memory card device and raw image helpers.
//
// The card format and the 0x81/0x52/0x57/0x53 serial protocol are documented by the
// PlayStation hardware and are implemented here from that description.

#include "memory_card.h"
#include "host.h"
#include "sio0.h"

#include "util/state_wrapper.h"

#include "common/bitutils.h"
#include "common/error.h"
#include "common/file_system.h"
#include "common/log.h"
#include "common/path.h"

#include <array>
#include <cstring>
#include <memory>
#include <optional>
#include <span>
#include <utility>

Log_SetChannel(MemoryCard);

namespace MemoryCard {
namespace {

constexpr u32 FRAME_SIZE = 128;
constexpr u32 BLOCK_SIZE = 8192;
constexpr u32 FRAMES_PER_BLOCK = BLOCK_SIZE / FRAME_SIZE;
constexpr u32 NUM_BLOCKS = DATA_SIZE / BLOCK_SIZE;
constexpr u32 NUM_DIRECTORY_ENTRIES = 15;
constexpr u32 MAX_FILE_BLOCKS = 15;

constexpr u32 DIRECTORY_STATE_OFFSET = 0;
constexpr u32 DIRECTORY_NEXT_OFFSET = 8;

constexpr u8 DIRECTORY_STATE_FREE = 0xA0;
constexpr u16 DIRECTORY_NEXT_END = 0xFFFF;

using DataArray = std::array<u8, DATA_SIZE>;

u8 GetFrameChecksum(const u8* frame)
{
  u8 checksum = frame[0];
  for (u32 i = 1; i < FRAME_SIZE - 1; i++)
    checksum ^= frame[i];
  return checksum;
}

bool CheckFrameChecksum(const u8* frame)
{
  return GetFrameChecksum(frame) == frame[FRAME_SIZE - 1];
}

void UpdateFrameChecksum(u8* frame)
{
  frame[FRAME_SIZE - 1] = GetFrameChecksum(frame);
}

u8* GetFrame(DataArray& data, u32 block, u32 frame)
{
  return &data[block * BLOCK_SIZE + frame * FRAME_SIZE];
}

const u8* GetFrame(const DataArray& data, u32 block, u32 frame)
{
  return &data[block * BLOCK_SIZE + frame * FRAME_SIZE];
}

u32 GetDirectoryState(const DataArray& data, u32 directory_frame)
{
  const u8* frame = GetFrame(data, 0, directory_frame);
  return static_cast<u32>(frame[DIRECTORY_STATE_OFFSET]) |
         (static_cast<u32>(frame[DIRECTORY_STATE_OFFSET + 1]) << 8) |
         (static_cast<u32>(frame[DIRECTORY_STATE_OFFSET + 2]) << 16) |
         (static_cast<u32>(frame[DIRECTORY_STATE_OFFSET + 3]) << 24);
}

u16 GetDirectoryNextBlock(const DataArray& data, u32 directory_frame)
{
  const u8* frame = GetFrame(data, 0, directory_frame);
  return static_cast<u16>(frame[DIRECTORY_NEXT_OFFSET] | (frame[DIRECTORY_NEXT_OFFSET + 1] << 8));
}

void FormatImage(DataArray& data)
{
  data.fill(0xFF);

  // Header frame.
  {
    u8* frame = GetFrame(data, 0, 0);
    std::memset(frame, 0, FRAME_SIZE);
    frame[0] = 'M';
    frame[1] = 'C';
    UpdateFrameChecksum(frame);
  }

  // Directory entries.
  for (u32 directory_frame = 1; directory_frame <= NUM_DIRECTORY_ENTRIES; directory_frame++)
  {
    u8* frame = GetFrame(data, 0, directory_frame);
    std::memset(frame, 0, FRAME_SIZE);
    frame[DIRECTORY_STATE_OFFSET] = DIRECTORY_STATE_FREE;
    frame[DIRECTORY_NEXT_OFFSET] = 0xFF;
    frame[DIRECTORY_NEXT_OFFSET + 1] = 0xFF;
    UpdateFrameChecksum(frame);
  }

  // Broken sector list.
  for (u32 directory_frame = 16; directory_frame < 36; directory_frame++)
  {
    u8* frame = GetFrame(data, 0, directory_frame);
    std::memset(frame, 0, FRAME_SIZE);
    frame[0] = 0xFF;
    frame[1] = 0xFF;
    frame[2] = 0xFF;
    frame[3] = 0xFF;
    frame[DIRECTORY_NEXT_OFFSET] = 0xFF;
    frame[DIRECTORY_NEXT_OFFSET + 1] = 0xFF;
    UpdateFrameChecksum(frame);
  }

  // Broken sector replacement data and unused frames.
  for (u32 directory_frame = 36; directory_frame < 63; directory_frame++)
    std::memset(GetFrame(data, 0, directory_frame), 0, FRAME_SIZE);

  // Write test frame.
  std::memcpy(GetFrame(data, 0, FRAMES_PER_BLOCK - 1), GetFrame(data, 0, 0), FRAME_SIZE);
}

bool ValidateImage(const DataArray& data, Error* error)
{
  const u8* header = GetFrame(data, 0, 0);
  if (header[0] != 'M' || header[1] != 'C')
  {
    Error::SetStringView(error, "Not a PlayStation memory card image (missing MC header).");
    return false;
  }
  if (!CheckFrameChecksum(header))
  {
    Error::SetStringView(error, "The memory card header checksum is invalid.");
    return false;
  }

  for (u32 directory_frame = 1; directory_frame <= NUM_DIRECTORY_ENTRIES; directory_frame++)
  {
    if (!CheckFrameChecksum(GetFrame(data, 0, directory_frame)))
    {
      Error::SetStringFmt(error, "The memory card directory entry {} checksum is invalid.", directory_frame);
      return false;
    }
  }

  // Walk every allocated file's block chain. Directory entries are frames 1-15, and a next block
  // number points to a block whose directory entry is the number plus one. Only the first
  // block of a file (state 0x51) starts a walk; middle (0x52) and last (0x53) entries are
  // reached through their file's chain, and starting at them would flag every multi-block
  // file as invalid.
  std::array<bool, NUM_BLOCKS> visited = {};
  visited[0] = true;
  for (u32 directory_frame = 1; directory_frame <= NUM_DIRECTORY_ENTRIES; directory_frame++)
  {
    const u32 state = GetDirectoryState(data, directory_frame);
    if (state != 0x51)
      continue;

    u32 block = directory_frame;
    u32 chain_length = 0;
    for (;;)
    {
      if (block >= NUM_BLOCKS || visited[block])
      {
        Error::SetStringFmt(error, "The memory card block chain from entry {} is invalid.", directory_frame);
        return false;
      }

      visited[block] = true;
      chain_length++;
      if (chain_length > MAX_FILE_BLOCKS)
      {
        Error::SetStringFmt(error, "The memory card block chain from entry {} is too long.", directory_frame);
        return false;
      }

      const u16 next = GetDirectoryNextBlock(data, block);
      if (next == DIRECTORY_NEXT_END)
        break;

      block = static_cast<u32>(next) + 1;
    }
  }

  return true;
}

class Card final : public SIO0::Device
{
public:
  Card() = default;
  ~Card() override = default;

  Card(const Card&) = delete;
  Card& operator=(const Card&) = delete;

  const std::string& GetPath() const { return m_path; }

  bool Open(const std::string& path, Error* error)
  {
    const std::optional<DynamicHeapArray<u8>> file_data = FileSystem::ReadBinaryFile(path.c_str(), error);
    if (!file_data.has_value())
    {
      Error::AddPrefixFmt(error, "Failed to read memory card '{}':\n", Path::GetFileName(path));
      return false;
    }

    if (file_data->size() != DATA_SIZE)
    {
      Error::SetStringFmt(error, "Memory card '{}' is {} bytes, expected {}.",
                          Path::GetFileName(path), file_data->size(), DATA_SIZE);
      return false;
    }

    DataArray data;
    std::memcpy(data.data(), file_data->data(), DATA_SIZE);
    if (!ValidateImage(data, error))
    {
      Error::AddPrefixFmt(error, "Memory card '{}' is invalid:\n", Path::GetFileName(path));
      return false;
    }

    m_data = data;
    m_path = path;
    m_changed = false;
    return true;
  }

  bool Flush(Error* error)
  {
    if (!m_changed)
      return true;
    if (m_path.empty())
      return false;

    if (!FileSystem::WriteAtomicRenamedFile(m_path, m_data.data(), m_data.size(), error))
      return false;

    m_changed = false;
    return true;
  }

  void Reset() override
  {
    ResetTransferState();
    m_flags = FLAG_NO_WRITE_YET;
  }

  void ResetTransferState() override
  {
    m_state = State::Idle;
    m_address = 0;
    m_sector_offset = 0;
    m_checksum = 0;
    m_last_byte = 0;
  }

  bool Transfer(u8 data_in, u8* data_out) override
  {
    bool ack = false;

    switch (m_state)
    {
      case State::Idle:
      {
        if (data_in == 0x81)
        {
          *data_out = 0xFF;
          ack = true;
          m_state = State::Command;
        }
      }
      break;

      case State::Command:
      {
        switch (data_in)
        {
          case 0x52: // read data
            *data_out = m_flags;
            ack = true;
            m_state = State::ReadCardID1;
            break;

          case 0x57: // write data
            *data_out = m_flags;
            ack = true;
            m_state = State::WriteCardID1;
            break;

          case 0x53: // get id
            *data_out = m_flags;
            ack = true;
            m_state = State::GetIDCardID1;
            break;

          default:
            ERROR_LOG("Invalid memory card command 0x{:02X}", data_in);
            *data_out = m_flags;
            ack = false;
            m_state = State::Idle;
            break;
        }
      }
      break;

      case State::ReadCardID1:
        *data_out = 0x5A;
        ack = true;
        m_state = State::ReadCardID2;
        break;

      case State::ReadCardID2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::ReadAddressMSB;
        break;

      case State::ReadAddressMSB:
        *data_out = 0x00;
        ack = true;
        m_address = ((m_address & 0x00FF) | (static_cast<u16>(data_in) << 8)) & 0x3FF;
        m_state = State::ReadAddressLSB;
        break;

      case State::ReadAddressLSB:
        *data_out = m_last_byte;
        ack = true;
        m_address = (m_address & 0xFF00) | ZeroExtend16(data_in);
        m_address &= 0x3FF;
        m_sector_offset = 0;
        m_state = State::ReadACK1;
        break;

      case State::ReadACK1:
        *data_out = 0x5C;
        ack = true;
        m_state = State::ReadACK2;
        break;

      case State::ReadACK2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::ReadConfirmAddressMSB;
        break;

      case State::ReadConfirmAddressMSB:
        *data_out = Truncate8(m_address >> 8);
        ack = true;
        m_state = State::ReadConfirmAddressLSB;
        break;

      case State::ReadConfirmAddressLSB:
        *data_out = Truncate8(m_address);
        ack = true;
        m_state = State::ReadData;
        break;

      case State::ReadData:
      {
        const u8 value = m_data[ZeroExtend32(m_address) * FRAME_SIZE + m_sector_offset];
        if (m_sector_offset == 0)
        {
          INFO_LOG("Reading memory card sector {}", m_address);
          m_checksum = Truncate8(m_address >> 8) ^ Truncate8(m_address) ^ value;
        }
        else
          m_checksum ^= value;

        *data_out = value;
        ack = true;

        m_sector_offset++;
        if (m_sector_offset == FRAME_SIZE)
        {
          m_sector_offset = 0;
          m_state = State::ReadChecksum;
        }
      }
      break;

      case State::ReadChecksum:
        *data_out = m_checksum;
        ack = true;
        m_state = State::ReadEnd;
        break;

      case State::ReadEnd:
        *data_out = 0x47;
        ack = true;
        m_state = State::Idle;
        break;

      case State::WriteCardID1:
        *data_out = 0x5A;
        ack = true;
        m_state = State::WriteCardID2;
        break;

      case State::WriteCardID2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::WriteAddressMSB;
        break;

      case State::WriteAddressMSB:
        *data_out = 0x00;
        ack = true;
        m_address = ((m_address & 0x00FF) | (static_cast<u16>(data_in) << 8)) & 0x3FF;
        m_state = State::WriteAddressLSB;
        break;

      case State::WriteAddressLSB:
        *data_out = m_last_byte;
        ack = true;
        m_address = (m_address & 0xFF00) | ZeroExtend16(data_in);
        m_address &= 0x3FF;
        m_sector_offset = 0;
        m_state = State::WriteData;
        break;

      case State::WriteData:
      {
        if (m_sector_offset == 0)
        {
          INFO_LOG("Writing memory card sector {}", m_address);
          m_checksum = Truncate8(m_address >> 8) ^ Truncate8(m_address) ^ data_in;
          m_flags &= ~FLAG_NO_WRITE_YET;
        }
        else
        {
          m_checksum ^= data_in;
        }

        const u32 offset = ZeroExtend32(m_address) * FRAME_SIZE + m_sector_offset;
        if (m_data[offset] != data_in)
        {
          m_data[offset] = data_in;
          m_changed = true;
        }

        *data_out = m_last_byte;
        ack = true;

        m_sector_offset++;
        if (m_sector_offset == FRAME_SIZE)
        {
          m_sector_offset = 0;
          m_state = State::WriteChecksum;
        }
      }
      break;

      case State::WriteChecksum:
        *data_out = m_checksum;
        ack = true;
        m_state = State::WriteACK1;
        break;

      case State::WriteACK1:
        *data_out = 0x5C;
        ack = true;
        m_state = State::WriteACK2;
        break;

      case State::WriteACK2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::WriteEnd;
        break;

      case State::WriteEnd:
      {
        *data_out = 0x47;
        ack = false;
        m_state = State::Idle;

        if (m_changed)
        {
          Error error;
          if (!Flush(&error))
          {
            ERROR_LOG("Failed to save memory card '{}': {}", Path::GetFileName(m_path),
                      error.GetDescription());
            m_flags |= FLAG_WRITE_ERROR;
          }
        }
      }
      break;

      case State::GetIDCardID1:
        *data_out = 0x5A;
        ack = true;
        m_state = State::GetIDCardID2;
        break;

      case State::GetIDCardID2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::GetIDACK1;
        break;

      case State::GetIDACK1:
        *data_out = 0x5C;
        ack = true;
        m_state = State::GetIDACK2;
        break;

      case State::GetIDACK2:
        *data_out = 0x5D;
        ack = true;
        m_state = State::GetID1;
        break;

      case State::GetID1:
        *data_out = 0x04;
        ack = true;
        m_state = State::GetID2;
        break;

      case State::GetID2:
        *data_out = 0x00;
        ack = true;
        m_state = State::GetID3;
        break;

      case State::GetID3:
        *data_out = 0x00;
        ack = true;
        m_state = State::GetID4;
        break;

      case State::GetID4:
        *data_out = 0x80;
        ack = true;
        m_state = State::Command;
        break;
    }

    m_last_byte = data_in;
    return ack;
  }

  bool DoState(StateWrapper& sw)
  {
    u32 state = static_cast<u32>(m_state);
    sw.Do(&state);
    sw.Do(&m_flags);
    sw.Do(&m_address);
    sw.Do(&m_sector_offset);
    sw.Do(&m_checksum);
    sw.Do(&m_last_byte);
    sw.DoArray(m_data.data(), m_data.size());
    sw.Do(&m_changed);

    if (sw.HasError())
      return false;

    if (sw.IsReading())
    {
      if (state > static_cast<u32>(State::GetID4))
        return false;

      m_state = static_cast<State>(state);
      // The data may differ from the file; always write it back after loading.
      m_changed = true;
    }

    return true;
  }

private:
  enum class State : u8
  {
    Idle,
    Command,

    ReadCardID1,
    ReadCardID2,
    ReadAddressMSB,
    ReadAddressLSB,
    ReadACK1,
    ReadACK2,
    ReadConfirmAddressMSB,
    ReadConfirmAddressLSB,
    ReadData,
    ReadChecksum,
    ReadEnd,

    WriteCardID1,
    WriteCardID2,
    WriteAddressMSB,
    WriteAddressLSB,
    WriteData,
    WriteChecksum,
    WriteACK1,
    WriteACK2,
    WriteEnd,

    GetIDCardID1,
    GetIDCardID2,
    GetIDACK1,
    GetIDACK2,
    GetID1,
    GetID2,
    GetID3,
    GetID4
  };

  static constexpr u8 FLAG_NO_WRITE_YET = 0x08;
  static constexpr u8 FLAG_WRITE_ERROR = 0x04;

  State m_state = State::Idle;
  u8 m_flags = FLAG_NO_WRITE_YET;
  u16 m_address = 0;
  u8 m_sector_offset = 0;
  u8 m_checksum = 0;
  u8 m_last_byte = 0;
  bool m_changed = false;
  std::string m_path;
  DataArray m_data = {};
};

std::array<std::unique_ptr<Card>, NUM_SLOTS> s_cards;

} // namespace

void Initialize()
{
  static constexpr const char* SETTING_KEYS[NUM_SLOTS] = {"Slot1", "Slot2"};

  for (u32 slot = 0; slot < NUM_SLOTS; slot++)
  {
    const std::string path = Host::GetStringSettingValue("MemoryCard", SETTING_KEYS[slot], "");
    if (path.empty())
      continue;

    Error error;
    if (!SetSlotPath(slot, path, &error))
      ERROR_LOG("Memory card slot {}: {}", slot + 1, error.GetDescription());
  }
}

void Shutdown()
{
  for (u32 slot = 0; slot < NUM_SLOTS; slot++)
  {
    if (!s_cards[slot])
      continue;

    Error error;
    if (!s_cards[slot]->Flush(&error))
      ERROR_LOG("Failed to save memory card '{}': {}", Path::GetFileName(s_cards[slot]->GetPath()),
                error.GetDescription());

    SIO0::SetMemoryCard(slot, nullptr);
    s_cards[slot].reset();
  }
}

void Reset()
{
  for (const std::unique_ptr<Card>& card : s_cards)
  {
    if (card)
      card->Reset();
  }
}

bool DoState(StateWrapper& sw)
{
  for (u32 slot = 0; slot < NUM_SLOTS; slot++)
  {
    bool present = (s_cards[slot] != nullptr);
    sw.Do(&present);
    if (!present)
      continue;

    Card* card = s_cards[slot].get();
    std::unique_ptr<Card> temporary;
    if (!card)
    {
      // Consume the card data even when nothing is inserted, so the rest of the state stays aligned.
      temporary = std::make_unique<Card>();
      card = temporary.get();
      if (sw.IsReading())
        WARNING_LOG("Save state contains memory card data for slot {}, but no card is inserted.", slot + 1);
    }

    if (!card->DoState(sw))
      return false;
  }

  return !sw.HasError();
}

bool SetSlotPath(u32 slot, const std::string& path, Error* error)
{
  if (slot >= NUM_SLOTS)
  {
    Error::SetStringView(error, "Invalid memory card slot.");
    return false;
  }

  const std::string current_path = s_cards[slot] ? s_cards[slot]->GetPath() : std::string();
  if (current_path == path)
    return true;

  if (!path.empty())
  {
    // The same file cannot be in both ports.
    const u32 other_slot = slot ^ 1u;
    if (s_cards[other_slot] && s_cards[other_slot]->GetPath() == path)
    {
      Error::SetStringFmt(error, "Memory card '{}' is already inserted in slot {}.", Path::GetFileName(path),
                          other_slot + 1);
      return false;
    }
  }

  if (s_cards[slot])
  {
    Error flush_error;
    if (!s_cards[slot]->Flush(&flush_error))
      WARNING_LOG("Failed to save memory card '{}' while ejecting: {}", Path::GetFileName(current_path),
                  flush_error.GetDescription());

    SIO0::SetMemoryCard(slot, nullptr);
    s_cards[slot].reset();
  }

  if (path.empty())
    return true;

  std::unique_ptr<Card> card = std::make_unique<Card>();
  if (!card->Open(path, error))
    return false;

  INFO_LOG("Memory card slot {}: {}", slot + 1, path);
  SIO0::SetMemoryCard(slot, card.get());
  s_cards[slot] = std::move(card);
  return true;
}

bool HasCard(u32 slot)
{
  return (slot < NUM_SLOTS) && (s_cards[slot] != nullptr);
}

std::string GetSlotPath(u32 slot)
{
  return (slot < NUM_SLOTS && s_cards[slot]) ? s_cards[slot]->GetPath() : std::string();
}

bool CreateBlankFile(const std::string& path, Error* error)
{
  DataArray data;
  FormatImage(data);
  return FileSystem::WriteAtomicRenamedFile(path, data.data(), data.size(), error);
}

bool ValidateFile(const std::string& path, Error* error)
{
  const std::optional<DynamicHeapArray<u8>> file_data = FileSystem::ReadBinaryFile(path.c_str(), error);
  if (!file_data.has_value())
  {
    Error::AddPrefixFmt(error, "Failed to read '{}':\n", Path::GetFileName(path));
    return false;
  }

  if (file_data->size() != DATA_SIZE)
  {
    Error::SetStringFmt(error, "File is {} bytes, expected {}.", file_data->size(), DATA_SIZE);
    return false;
  }

  DataArray data;
  std::memcpy(data.data(), file_data->data(), DATA_SIZE);
  return ValidateImage(data, error);
}

bool ImportFile(const std::string& source, const std::string& destination, Error* error)
{
  const std::optional<DynamicHeapArray<u8>> file_data = FileSystem::ReadBinaryFile(source.c_str(), error);
  if (!file_data.has_value())
  {
    Error::AddPrefixFmt(error, "Failed to read '{}':\n", Path::GetFileName(source));
    return false;
  }

  if (file_data->size() != DATA_SIZE)
  {
    Error::SetStringFmt(error, "File is {} bytes, expected {}.", file_data->size(), DATA_SIZE);
    return false;
  }

  DataArray data;
  std::memcpy(data.data(), file_data->data(), DATA_SIZE);
  if (!ValidateImage(data, error))
    return false;

  return FileSystem::WriteAtomicRenamedFile(destination, data.data(), data.size(), error);
}

} // namespace MemoryCard
