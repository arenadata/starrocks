// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

#include "formats/parquet/page_reader.h"

#include <gtest/gtest.h>

#include <iostream>

#include "exec/hdfs_scanner.h"
#include "formats/parquet/column_reader.h"
#include "fs/fs_memory.h"
#include "gen_cpp/parquet_types.h"
#include "io/shared_buffered_input_stream.h"
#include "io/string_input_stream.h"
#include "util/thrift_util.h"
namespace starrocks::parquet {

class ParquetPageReaderTest : public testing::Test {
public:
    ParquetPageReaderTest() = default;
    ~ParquetPageReaderTest() override = default;
};

TEST_F(ParquetPageReaderTest, Normal) {
    std::string buffer;
    HdfsScanStats stats;

    // page 0
    {
        tparquet::PageHeader page_header;
        page_header.type = tparquet::PageType::DATA_PAGE;
        page_header.uncompressed_page_size = 100;
        page_header.compressed_page_size = 100;
        page_header.data_page_header.num_values = 10;

        ThriftSerializer ser(true, 100);
        uint32_t len = 0;
        uint8_t* header_ser = nullptr;
        CHECK(ser.serialize(&page_header, &len, &header_ser).ok());
        buffer.append((char*)header_ser, len);

        buffer.resize(buffer.size() + page_header.compressed_page_size);
    }

    size_t page_1_size = buffer.size();
    // page 1
    {
        tparquet::PageHeader page_header;
        page_header.type = tparquet::PageType::DATA_PAGE;
        page_header.uncompressed_page_size = 200;
        page_header.compressed_page_size = 300;
        page_header.data_page_header.num_values = 20;

        ThriftSerializer ser(true, 100);
        uint32_t len = 0;
        uint8_t* header_ser = nullptr;
        CHECK(ser.serialize(&page_header, &len, &header_ser).ok());
        buffer.append((char*)header_ser, len);

        buffer.resize(buffer.size() + page_header.compressed_page_size);
    }

    size_t total_size = buffer.size();

    RandomAccessFile file(std::make_shared<io::StringInputStream>(std::move(buffer)), "string-file");

    io::SharedBufferedInputStream stream(file.stream(), file.filename(), file.get_size().value());

    ColumnReaderOptions opts;
    opts.stats = &stats;
    tparquet::ColumnChunk chunk;
    chunk.meta_data.num_values = 30;
    chunk.meta_data.codec = tparquet::CompressionCodec::ZSTD;
    PageReader reader(&stream, 0, total_size, chunk, opts);

    // read page 1
    auto st = reader.next_header();
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(100, reader.current_header()->uncompressed_page_size);

    // read page 2
    reader.seek_to_offset(page_1_size);
    st = reader.next_header();
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(200, reader.current_header()->uncompressed_page_size);

    // read out-of-page
    reader.seek_to_offset(total_size);
    st = reader.next_header();
    ASSERT_FALSE(st.ok());
}

TEST_F(ParquetPageReaderTest, ExtraBytes) {
    std::string buffer;
    HdfsScanStats stats;

    // page 0
    {
        tparquet::PageHeader page_header;
        page_header.type = tparquet::PageType::DATA_PAGE;
        page_header.uncompressed_page_size = 100;
        page_header.compressed_page_size = 100;
        page_header.data_page_header.num_values = 10;

        ThriftSerializer ser(true, 100);
        uint32_t len = 0;
        uint8_t* header_ser = nullptr;
        CHECK(ser.serialize(&page_header, &len, &header_ser).ok());
        buffer.append((char*)header_ser, len);

        buffer.resize(buffer.size() + page_header.compressed_page_size);
    }

    size_t page_1_size = buffer.size();
    // page 1
    {
        tparquet::PageHeader page_header;
        page_header.type = tparquet::PageType::DATA_PAGE;
        page_header.uncompressed_page_size = 200;
        page_header.compressed_page_size = 300;
        page_header.data_page_header.num_values = 20;

        ThriftSerializer ser(true, 100);
        uint32_t len = 0;
        uint8_t* header_ser = nullptr;
        CHECK(ser.serialize(&page_header, &len, &header_ser).ok());
        buffer.append((char*)header_ser, len);

        buffer.resize(buffer.size() + page_header.compressed_page_size);
    }
    size_t page_2_size = buffer.size();

    size_t extra_nbytes = 10;
    buffer.resize(buffer.size() + extra_nbytes);
    size_t total_size = buffer.size();

    RandomAccessFile file(std::make_shared<io::StringInputStream>(std::move(buffer)), "string-file");

    io::SharedBufferedInputStream stream(file.stream(), file.filename(), file.get_size().value());

    ColumnReaderOptions opts;
    opts.stats = &stats;
    tparquet::ColumnChunk chunk;
    chunk.meta_data.num_values = 30;
    chunk.meta_data.codec = tparquet::CompressionCodec::ZSTD;
    PageReader reader(&stream, 0, total_size, chunk, opts);

    // read page 1
    auto st = reader.next_header();
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(100, reader.current_header()->uncompressed_page_size);

    // read page 2
    reader.seek_to_offset(page_1_size);
    st = reader.next_header();
    ASSERT_TRUE(st.ok());
    ASSERT_EQ(200, reader.current_header()->uncompressed_page_size);

    // read out-of-page
    ASSERT_TRUE(reader.seek_to_offset(page_2_size).ok());
    st = reader.next_header();
    ASSERT_FALSE(st.ok());
}

TEST_F(ParquetPageReaderTest, LegacyImpalaDictionaryRequiresMatchingMetadata) {
    tparquet::Statistics stats;
    stats.__set_null_count(2);
    tparquet::ColumnMetaData column;
    column.num_values = 2;
    column.codec = tparquet::CompressionCodec::ZSTD;
    column.__set_statistics(stats);
    tparquet::ColumnChunk chunk;
    chunk.__set_meta_data(column);

    tparquet::DictionaryPageHeader dict;
    dict.encoding = tparquet::Encoding::PLAIN;
    dict.num_values = 0;
    tparquet::PageHeader page;
    page.type = tparquet::PageType::DICTIONARY_PAGE;
    page.compressed_page_size = 64;
    page.uncompressed_page_size = 0;
    page.__set_dictionary_page_header(dict);

    auto read = [&](const std::string& writer) -> Status {
        tparquet::FileMetaData metadata;
        metadata.__set_created_by(writer);
        metadata.schema.resize(2);
        metadata.schema[0].__set_num_children(1);
        metadata.schema[1].__set_name("field");
        metadata.schema[1].__set_type(tparquet::Type::BYTE_ARRAY);
        metadata.schema[1].__set_repetition_type(tparquet::FieldRepetitionType::OPTIONAL);
        FileMetaData file_metadata;
        RETURN_IF_ERROR(file_metadata.init(metadata, true));

        ThriftSerializer ser(true, 100);
        uint32_t len = 0;
        uint8_t* header = nullptr;
        RETURN_IF_ERROR(ser.serialize(&page, &len, &header));
        std::string buffer(reinterpret_cast<char*>(header), len);
        buffer.append(page.compressed_page_size, '\0');
        const size_t size = buffer.size();
        io::StringInputStream stream(std::move(buffer));
        HdfsScanStats counters;
        ColumnReaderOptions opts;
        opts.stats = &counters;
        opts.file_meta_data = &file_metadata;
        PageReader reader(&stream, 0, size, chunk, opts);
        RETURN_IF_ERROR(reader.next_header());
        return reader.read_and_decompress_page_data().status();
    };

    const std::string impala = "impala version 4.5.0 (build abc)";
    ASSERT_TRUE(read(impala).ok());
    EXPECT_TRUE(read("parquet-cpp-arrow version 19.0.1").is_invalid_argument());
    EXPECT_TRUE(read("").is_invalid_argument());
    page.compressed_page_size = 63;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    page.compressed_page_size = 64;
    page.uncompressed_page_size = 1;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    page.uncompressed_page_size = 0;
    page.dictionary_page_header.num_values = 1;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    page.dictionary_page_header.num_values = 0;
    page.type = tparquet::PageType::DATA_PAGE;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    page.type = tparquet::PageType::DICTIONARY_PAGE;
    page.__set_crc(1);
    EXPECT_TRUE(read(impala).is_invalid_argument());
    page.__isset.crc = false;
    chunk.__isset.crypto_metadata = true;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    chunk.__isset.crypto_metadata = false;
    chunk.meta_data.statistics.null_count = 1;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    chunk.meta_data.statistics.__isset.null_count = false;
    EXPECT_TRUE(read(impala).is_invalid_argument());
    chunk.meta_data.statistics = stats;
    chunk.meta_data.statistics.__set_distinct_count(1);
    EXPECT_TRUE(read(impala).is_invalid_argument());
    chunk.meta_data.statistics = stats;
    chunk.meta_data.statistics.__set_min_value("x");
    EXPECT_TRUE(read(impala).is_invalid_argument());
    chunk.meta_data.statistics = stats;
    chunk.meta_data.__isset.statistics = false;
    EXPECT_TRUE(read(impala).is_invalid_argument());
}

} // namespace starrocks::parquet
